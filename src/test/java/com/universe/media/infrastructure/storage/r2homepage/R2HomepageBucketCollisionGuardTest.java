package com.universe.media.infrastructure.storage.r2homepage;

import com.universe.media.infrastructure.storage.r2.R2StorageProperties;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2movie.R2MovieStorageProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class R2HomepageBucketCollisionGuardTest {

    private static final String ACCOUNT_1_ENDPOINT = "https://acct1.r2.cloudflarestorage.com";
    private static final String ACCOUNT_2_ENDPOINT = "https://acct2.r2.cloudflarestorage.com";
    private static final String HOMEPAGE_CDN = "https://home-media.kiemlaiuni.com";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withPropertyValues(
                    "media.hls.storage.r2.enabled=false",
                    "media.hls.hybrid.storage.enabled=false",
                    "media.hls.hybrid.public-source-delivery.enabled=false"
            )
            .withUserConfiguration(
                    R2HomepageVideoStorageProperties.class,
                    R2HomepageBucketCollisionGuard.class,
                    R2MovieStorageProperties.class,
                    R2StorageProperties.class,
                    R2HlsStorageProperties.class,
                    HybridR2HlsStorageProperties.class
            );

    @Test
    @DisplayName("F02-1: Homepage R2 disabled allows existing r2-movie/r2 buckets without rejecting startup")
    void disabledHomepageProviderDoesNotRejectProtectedBuckets() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=false",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-movie.bucket=kiemlai-screen",
                        "media.storage.r2-movie.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-movie.access-key-id=movie-ak",
                        "media.storage.r2-movie.secret-access-key=movie-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(R2HomepageVideoStorageProperties.class);
                    assertThat(ctx).doesNotHaveBean(R2HomepageBucketCollisionGuard.class);
                    assertThat(ctx).hasSingleBean(R2MovieStorageProperties.class);
                });
    }

    @Test
    @DisplayName("F02-2: Distinct physical buckets on the same R2 endpoint are allowed")
    void distinctBucketsOnSameEndpointStartCleanly() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-homepage.access-key-id=home-ak",
                        "media.storage.r2-homepage.secret-access-key=home-sk",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.storage.r2-movie.bucket=kiemlai-movie-private",
                        "media.storage.r2-movie.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-movie.access-key-id=movie-ak",
                        "media.storage.r2-movie.secret-access-key=movie-sk",
                        "media.storage.r2.bucket=kiemlai-r2-private",
                        "media.storage.r2.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2.access-key-id=r2-ak",
                        "media.storage.r2.secret-access-key=r2-sk",
                        "media.hls.storage.r2.enabled=true",
                        "media.storage.r2-hls.bucket=kiemlai-hls-artifacts",
                        "media.storage.r2-hls.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls.access-key-id=hls-ak",
                        "media.storage.r2-hls.secret-access-key=hls-sk",
                        "media.hls.hybrid.storage.enabled=true",
                        "media.storage.r2-hls-public.bucket=kiemlai-hls-public",
                        "media.storage.r2-hls-public.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls-public.access-key-id=hpub-ak",
                        "media.storage.r2-hls-public.secret-access-key=hpub-sk",
                        "media.storage.r2-hls-private.bucket=kiemlai-hls-private-audio",
                        "media.storage.r2-hls-private.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls-private.access-key-id=hpriv-ak",
                        "media.storage.r2-hls-private.secret-access-key=hpriv-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(R2HomepageBucketCollisionGuard.class);
                });
    }

    @Test
    @DisplayName("F02-3: Same bucket name on a different R2 account endpoint is distinct and allowed")
    void sameBucketOnDifferentAccountEndpointIsAllowed() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-homepage.access-key-id=home-ak",
                        "media.storage.r2-homepage.secret-access-key=home-sk",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.storage.r2-movie.bucket=kiemlai-screen",
                        "media.storage.r2-movie.endpoint=" + ACCOUNT_2_ENDPOINT,
                        "media.storage.r2-movie.access-key-id=movie-ak",
                        "media.storage.r2-movie.secret-access-key=movie-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(R2HomepageBucketCollisionGuard.class);
                });
    }

    @Test
    @DisplayName("F02-4: Conflicting active r2-movie bucket on normalized same endpoint fails startup without leaking secrets")
    void conflictingMovieBucketFailsClosedWithoutSecretLeak() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT + "/",
                        "media.storage.r2-homepage.access-key-id=SUPER_SECRET_HOME_AK",
                        "media.storage.r2-homepage.secret-access-key=SUPER_SECRET_HOME_SK",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.storage.r2-movie.bucket=KIEMLAI-SCREEN",
                        "media.storage.r2-movie.endpoint=https://ACCT1.r2.cloudflarestorage.com:443",
                        "media.storage.r2-movie.access-key-id=SUPER_SECRET_MOVIE_AK",
                        "media.storage.r2-movie.secret-access-key=SUPER_SECRET_MOVIE_SK"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class);
                    String msg = rootMessage(ctx.getStartupFailure());
                    assertThat(msg)
                            .contains("r2-homepage")
                            .contains("r2-movie")
                            .contains("kiemlai-screen")
                            .doesNotContain("SUPER_SECRET_HOME_AK")
                            .doesNotContain("SUPER_SECRET_HOME_SK")
                            .doesNotContain("SUPER_SECRET_MOVIE_AK")
                            .doesNotContain("SUPER_SECRET_MOVIE_SK");
                });
    }

    @Test
    @DisplayName("F02-5: Conflicting active ordinary private r2 bucket fails startup")
    void conflictingOrdinaryPrivateR2BucketFailsClosed() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-homepage.access-key-id=home-ak",
                        "media.storage.r2-homepage.secret-access-key=home-sk",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.storage.r2.bucket=kiemlai-screen",
                        "media.storage.r2.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2.access-key-id=r2-ak",
                        "media.storage.r2.secret-access-key=r2-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(rootMessage(ctx.getStartupFailure()))
                            .contains("r2-homepage")
                            .contains("[r2]")
                            .contains("kiemlai-screen");
                });
    }

    @Test
    @DisplayName("F02-6: Conflicting active r2-hls bucket fails startup")
    void conflictingR2HlsBucketFailsClosed() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-homepage.access-key-id=home-ak",
                        "media.storage.r2-homepage.secret-access-key=home-sk",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.hls.storage.r2.enabled=true",
                        "media.storage.r2-hls.bucket=kiemlai-screen",
                        "media.storage.r2-hls.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls.access-key-id=hls-ak",
                        "media.storage.r2-hls.secret-access-key=hls-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(rootMessage(ctx.getStartupFailure()))
                            .contains("r2-homepage")
                            .contains("r2-hls")
                            .contains("kiemlai-screen");
                });
    }

    @Test
    @DisplayName("F02-7: Conflicting active hybrid r2-hls-private bucket fails startup")
    void conflictingHybridPrivateHlsBucketFailsClosed() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-homepage.access-key-id=home-ak",
                        "media.storage.r2-homepage.secret-access-key=home-sk",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.hls.hybrid.storage.enabled=true",
                        "media.storage.r2-hls-public.bucket=kiemlai-hls-public",
                        "media.storage.r2-hls-public.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls-public.access-key-id=hpub-ak",
                        "media.storage.r2-hls-public.secret-access-key=hpub-sk",
                        "media.storage.r2-hls-private.bucket=kiemlai-screen",
                        "media.storage.r2-hls-private.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls-private.access-key-id=hpriv-ak",
                        "media.storage.r2-hls-private.secret-access-key=hpriv-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(rootMessage(ctx.getStartupFailure()))
                            .contains("r2-homepage")
                            .contains("r2-hls-private")
                            .contains("kiemlai-screen");
                });
    }

    @Test
    @DisplayName("F02-8: Conflicting active hybrid r2-hls-public bucket fails startup")
    void conflictingHybridPublicHlsBucketFailsClosed() {
        contextRunner
                .withPropertyValues(
                        "media.storage.r2-homepage.enabled=true",
                        "media.storage.r2-homepage.bucket=kiemlai-screen",
                        "media.storage.r2-homepage.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-homepage.access-key-id=home-ak",
                        "media.storage.r2-homepage.secret-access-key=home-sk",
                        "media.storage.r2-homepage.public-base-url=" + HOMEPAGE_CDN,
                        "media.hls.hybrid.storage.enabled=true",
                        "media.storage.r2-hls-public.bucket=kiemlai-screen",
                        "media.storage.r2-hls-public.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls-public.access-key-id=hpub-ak",
                        "media.storage.r2-hls-public.secret-access-key=hpub-sk",
                        "media.storage.r2-hls-private.bucket=kiemlai-hls-private-audio",
                        "media.storage.r2-hls-private.endpoint=" + ACCOUNT_1_ENDPOINT,
                        "media.storage.r2-hls-private.access-key-id=hpriv-ak",
                        "media.storage.r2-hls-private.secret-access-key=hpriv-sk"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(rootMessage(ctx.getStartupFailure()))
                            .contains("r2-homepage")
                            .contains("r2-hls-public")
                            .contains("kiemlai-screen");
                });
    }

    private static String rootMessage(Throwable t) {
        Throwable curr = t;
        while (curr.getCause() != null) {
            curr = curr.getCause();
        }
        return curr.getMessage() == null ? "" : curr.getMessage();
    }
}
