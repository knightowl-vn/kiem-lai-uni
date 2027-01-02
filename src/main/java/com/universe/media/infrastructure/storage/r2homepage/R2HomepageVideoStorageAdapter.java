package com.universe.media.infrastructure.storage.r2homepage;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.exceptions.StorageObjectNotFoundException;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.StoredBinaryObject;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * Isolated Cloudflare R2 {@link BinaryStoragePort} dedicated exclusively to public decorative Homepage videos
 * ({@code r2-homepage}, UIUX-HOME06C.2B).
 *
 * <p>Core safety guarantees:
 * <ul>
 *     <li>Dormant by default ({@code media.storage.r2-homepage.enabled=false}).</li>
 *     <li>Logical provider identity {@code r2-homepage} stays independent from {@code r2}, {@code r2-movie},
 *         {@code r2-hls-*}, and {@code b2}.</li>
 *     <li>Strict object-key namespace confinement to {@code homepage/videos/} on every store, open, and delete call.</li>
 *     <li>CREATE-ONLY immutable uploads via {@code If-None-Match: *} with {@code Cache-Control: public, max-age=31536000, immutable}.</li>
 *     <li>Returns authoritative Custom Domain HTTPS {@code publicUrl} without ever logging or leaking credentials.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "media.storage.r2-homepage", name = "enabled", havingValue = "true")
public class R2HomepageVideoStorageAdapter implements BinaryStoragePort, AutoCloseable {

    public static final StorageProviderId PROVIDER_ID = StorageProviderId.of("r2-homepage");
    public static final String NAMESPACE_PREFIX = "homepage/videos/";
    public static final String IMMUTABLE_CACHE_CONTROL = "public, max-age=31536000, immutable";
    private static final int BUFFER_SIZE = 8192;

    private final String bucket;
    private final String publicBaseUrl;
    private final S3Client s3Client;
    private final boolean ownsS3Client;
    private final Path tempDirectory;

    @Autowired
    public R2HomepageVideoStorageAdapter(R2HomepageVideoStorageProperties properties) {
        this(
                Objects.requireNonNull(properties, "R2HomepageVideoStorageProperties cannot be null.").bucket(),
                properties.publicBaseUrl(),
                createS3Client(properties),
                true,
                null
        );
    }

    public R2HomepageVideoStorageAdapter(String bucket, String publicBaseUrl, S3Client s3Client) {
        this(bucket, publicBaseUrl, s3Client, false, null);
    }

    R2HomepageVideoStorageAdapter(String bucket, String publicBaseUrl, S3Client s3Client, Path tempDirectory) {
        this(bucket, publicBaseUrl, s3Client, false, tempDirectory);
    }

    private R2HomepageVideoStorageAdapter(
            String bucket,
            String publicBaseUrl,
            S3Client s3Client,
            boolean ownsS3Client,
            Path tempDirectory
    ) {
        this.bucket = Objects.requireNonNull(bucket, "Bucket cannot be null.");
        this.publicBaseUrl = R2HomepageVideoStorageProperties.validateHttpsUri(
                publicBaseUrl,
                "media.storage.r2-homepage.public-base-url",
                true
        );
        this.s3Client = Objects.requireNonNull(s3Client, "S3Client cannot be null.");
        this.ownsS3Client = ownsS3Client;
        this.tempDirectory = tempDirectory;
    }

    private static S3Client createS3Client(R2HomepageVideoStorageProperties properties) {
        S3Configuration serviceConfig = S3Configuration.builder()
                .pathStyleAccessEnabled(true)
                .chunkedEncodingEnabled(false)
                .build();

        return S3Client.builder()
                .endpointOverride(URI.create(properties.endpoint()))
                .region(Region.of(properties.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKeyId(), properties.secretAccessKey())
                ))
                .serviceConfiguration(serviceConfig)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
    }

    public static void assertNamespaceConfined(StorageKey key) {
        Objects.requireNonNull(key, "StorageKey cannot be null.");
        String value = key.value();
        if (!value.startsWith(NAMESPACE_PREFIX)
                || value.length() <= NAMESPACE_PREFIX.length()
                || value.contains("..")
                || value.contains("\\")
                || value.startsWith("/")
                || value.contains("//")) {
            throw new StorageException(
                    "Homepage decorative video storage operation rejected: key must stay strictly within '"
                            + NAMESPACE_PREFIX + "' namespace."
            );
        }
    }

    @Override
    public StorageProviderId providerId() {
        return PROVIDER_ID;
    }

    @Override
    public StoredBinaryObject store(
            StorageKey key,
            InputStream content,
            long sizeBytes,
            MimeType mimeType
    ) {
        assertNamespaceConfined(key);
        Objects.requireNonNull(content, "Content InputStream cannot be null.");
        Objects.requireNonNull(mimeType, "MimeType cannot be null.");

        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("sizeBytes must be positive: " + sizeBytes);
        }

        Path tempFile = null;
        try {
            tempFile = createTempFile();
            long bytesWritten = 0;
            byte[] buffer = new byte[BUFFER_SIZE];

            try (OutputStream out = Files.newOutputStream(tempFile, StandardOpenOption.WRITE)) {
                int read;
                while ((read = content.read(buffer)) != -1) {
                    bytesWritten += read;
                    if (bytesWritten > sizeBytes) {
                        throw new StorageException(
                                "Payload size exceeded declared sizeBytes: declared=" + sizeBytes
                                        + ", received at least=" + bytesWritten
                        );
                    }
                    out.write(buffer, 0, read);
                }
                out.flush();
            }

            if (bytesWritten != sizeBytes) {
                throw new StorageException(
                        "Payload size mismatch: declared=" + sizeBytes + ", received=" + bytesWritten
                );
            }

            PutObjectRequest putRequest = PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(key.value())
                    .contentLength(sizeBytes)
                    .contentType(mimeType.value())
                    .cacheControl(IMMUTABLE_CACHE_CONTROL)
                    .ifNoneMatch("*")
                    .build();

            try {
                s3Client.putObject(putRequest, RequestBody.fromFile(tempFile));
                String publicUrl = publicBaseUrl + "/" + key.value();
                return new StoredBinaryObject(StorageLocation.of(PROVIDER_ID, key), publicUrl);
            } catch (S3Exception e) {
                if (isPreconditionFailed(e)) {
                    throw new StorageObjectAlreadyExistsException(key, e);
                }
                throw new StorageException("Failed to store Homepage decorative video for key: " + key.value(), e);
            } catch (AwsServiceException | SdkClientException e) {
                throw new StorageException("Failed to store Homepage decorative video for key: " + key.value(), e);
            }
        } catch (StorageException e) {
            throw e;
        } catch (IOException e) {
            throw new StorageException("Failed to stage Homepage decorative video for key: " + key.value(), e);
        } catch (Exception e) {
            throw new StorageException("Failed to store Homepage decorative video for key: " + key.value(), e);
        } finally {
            deleteQuietly(tempFile);
        }
    }

    @Override
    public InputStream open(StorageKey key) {
        assertNamespaceConfined(key);
        GetObjectRequest getRequest = GetObjectRequest.builder()
                .bucket(bucket)
                .key(key.value())
                .build();
        try {
            return s3Client.getObject(getRequest);
        } catch (NoSuchKeyException e) {
            throw new StorageObjectNotFoundException(key, e);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                throw new StorageObjectNotFoundException(key, e);
            }
            throw new StorageException("Failed to open Homepage decorative video for key: " + key.value(), e);
        } catch (AwsServiceException | SdkClientException e) {
            throw new StorageException("Failed to open Homepage decorative video for key: " + key.value(), e);
        }
    }

    @Override
    public InputStream openRange(StorageKey key, long startInclusive, long length) {
        assertNamespaceConfined(key);
        if (startInclusive < 0) {
            throw new IllegalArgumentException("startInclusive cannot be negative: " + startInclusive);
        }
        if (length <= 0) {
            throw new IllegalArgumentException("length must be positive: " + length);
        }
        long endInclusive = Math.addExact(startInclusive, length - 1);
        GetObjectRequest rangeRequest = GetObjectRequest.builder()
                .bucket(bucket)
                .key(key.value())
                .range("bytes=" + startInclusive + "-" + endInclusive)
                .build();
        try {
            return s3Client.getObject(rangeRequest);
        } catch (NoSuchKeyException e) {
            throw new StorageObjectNotFoundException(key, e);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                throw new StorageObjectNotFoundException(key, e);
            }
            throw new StorageException("Failed to open Homepage decorative video range for key: " + key.value(), e);
        } catch (AwsServiceException | SdkClientException e) {
            throw new StorageException("Failed to open Homepage decorative video range for key: " + key.value(), e);
        }
    }

    @Override
    public void delete(StorageKey key) {
        assertNamespaceConfined(key);
        DeleteObjectRequest deleteRequest = DeleteObjectRequest.builder()
                .bucket(bucket)
                .key(key.value())
                .build();
        try {
            s3Client.deleteObject(deleteRequest);
        } catch (NoSuchKeyException e) {
            // Idempotent success
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return;
            }
            throw new StorageException("Failed to delete Homepage decorative video for key: " + key.value(), e);
        } catch (AwsServiceException | SdkClientException e) {
            throw new StorageException("Failed to delete Homepage decorative video for key: " + key.value(), e);
        }
    }

    @Override
    @PreDestroy
    public void close() {
        if (ownsS3Client && s3Client != null) {
            s3Client.close();
        }
    }

    private Path createTempFile() throws IOException {
        if (tempDirectory != null) {
            return Files.createTempFile(tempDirectory, "r2-homepage-video-", ".tmp");
        }
        return Files.createTempFile("r2-homepage-video-", ".tmp");
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isPreconditionFailed(S3Exception e) {
        if (e.statusCode() == 412) {
            return true;
        }
        String errorCode = (e.awsErrorDetails() != null) ? e.awsErrorDetails().errorCode() : null;
        return "PreconditionFailed".equalsIgnoreCase(errorCode)
                || "AtLeastOneConditionFailed".equalsIgnoreCase(errorCode);
    }
}
