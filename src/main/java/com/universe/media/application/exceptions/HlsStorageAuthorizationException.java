package com.universe.media.application.exceptions;

import java.util.Locale;
import java.util.Set;

/**
 * Deterministic storage authorization, credential, or bucket/account configuration failure
 * (e.g., HTTP 401/403, AccessDenied, InvalidAccessKeyId, SignatureDoesNotMatch, ExpiredToken,
 * NoSuchBucket). Must NOT trigger automatic re-encoding retries of expensive video jobs.
 *
 * <p>Never embeds access keys, secret keys, signatures, or raw credentials in messages.
 */
public class HlsStorageAuthorizationException extends StorageException {

    private static final long serialVersionUID = 1L;
    public static final String ERROR_CODE = "HLS_STORAGE_AUTHORIZATION_OR_CONFIG_ERROR";

    private static final Set<String> AUTH_OR_CONFIG_ERROR_CODES = Set.of(
            "accessdenied",
            "invalidaccesskeyid",
            "signaturedoesnotmatch",
            "expiredtoken",
            "expiredtokenexception",
            "invalidtoken",
            "invalidclienttokenid",
            "nosuchbucket",
            "invalidbucketname",
            "authorizationheadermalformed",
            "accountproblem"
    );

    private final int httpStatus;
    private final String s3ErrorCode;
    private final String bucketName;
    private final String operation;
    private final String diagnosticKey;

    public HlsStorageAuthorizationException(
            int httpStatus,
            String s3ErrorCode,
            String bucketName,
            String operation,
            String diagnosticKey,
            String message
    ) {
        this(httpStatus, s3ErrorCode, bucketName, operation, diagnosticKey, message, null);
    }

    public HlsStorageAuthorizationException(
            int httpStatus,
            String s3ErrorCode,
            String bucketName,
            String operation,
            String diagnosticKey,
            String message,
            Throwable cause
    ) {
        super(ERROR_CODE, message, cause);
        this.httpStatus = httpStatus;
        this.s3ErrorCode = normalizeNullable(s3ErrorCode);
        this.bucketName = normalizeNullable(bucketName);
        this.operation = normalizeNullable(operation);
        this.diagnosticKey = normalizeNullable(diagnosticKey);
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String s3ErrorCode() {
        return s3ErrorCode;
    }

    public String bucketName() {
        return bucketName;
    }

    public String operation() {
        return operation;
    }

    public String diagnosticKey() {
        return diagnosticKey;
    }

    public static boolean isAuthorizationOrConfigError(int httpStatus, String errorCode, String message) {
        if (httpStatus == 401 || httpStatus == 403) {
            return true;
        }
        if (errorCode != null && AUTH_OR_CONFIG_ERROR_CODES.contains(errorCode.trim().toLowerCase(Locale.ROOT))) {
            return true;
        }
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("http 401")
                || lower.contains("http 403")
                || lower.contains("status code: 401")
                || lower.contains("status code: 403")
                || lower.contains("accessdenied")
                || lower.contains("access denied")
                || lower.contains("invalidaccesskeyid")
                || lower.contains("signaturedoesnotmatch")
                || lower.contains("expiredtoken")
                || lower.contains("invalidtoken")
                || lower.contains("invalidclienttokenid")
                || lower.contains("nosuchbucket")
                || lower.contains("invalidbucketname")
                || lower.contains("authorizationheadermalformed")
                || lower.contains("accountproblem");
    }

    /**
     * Secret-safe actionable Vietnamese message for Screen Admin diagnostics.
     */
    public String actionableVietnameseMessage() {
        String bucketPart = bucketName != null ? "bucket '" + bucketName + "'" : "bucket R2";
        String statusPart;
        if (httpStatus > 0 && s3ErrorCode != null) {
            statusPart = "HTTP " + httpStatus + " " + s3ErrorCode;
        } else if (httpStatus > 0) {
            statusPart = "HTTP " + httpStatus;
        } else if (s3ErrorCode != null) {
            statusPart = s3ErrorCode;
        } else {
            statusPart = "lỗi xác thực/cấu hình";
        }
        return "Không có quyền ghi/đọc trên kho lưu trữ R2 (" + bucketPart + ", " + statusPart
                + "). Vui lòng kiểm tra R2 API Token (quyền Object Read & Write), Access Key/Secret Key và cấu hình "
                + "bucket/account trong .env rồi bấm Thử lại.";
    }

    private static String normalizeNullable(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed;
    }
}
