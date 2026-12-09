package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;

import java.util.Locale;

/**
 * Infrastructure configuration mode controlling how an HLS packaging worker isolates
 * local-source versus cloud-source packaging jobs (MS-08 CP05-A / AUD-12).
 *
 * <ul>
 *   <li>{@link #AUTO}: resolves to {@link #LOCAL_FIRST_ONLY} when {@code media.hls.local-first.enabled=true}
 *       (dedicated workstation worker claims only authorized local-source jobs) and to {@link #CLOUD_ONLY}
 *       when {@code media.hls.local-first.enabled=false} (cloud workers never claim or mutate local-source jobs).</li>
 *   <li>{@link #LOCAL_FIRST_ONLY}: claims strictly {@code local-source} jobs; fails closed at startup if
 *       {@code media.hls.local-first.enabled=false}.</li>
 *   <li>{@link #CLOUD_ONLY}: excludes {@code local-source} jobs regardless of local-first enablement.</li>
 *   <li>{@link #ALL}: permits both cloud-source and local-source jobs; fails closed at startup if
 *       {@code media.hls.local-first.enabled=false} so non-local workers cannot claim local-source jobs.</li>
 * </ul>
 */
public enum HlsWorkerSourceLocalityMode {
    AUTO,
    LOCAL_FIRST_ONLY,
    CLOUD_ONLY,
    ALL;

    public static HlsWorkerSourceLocalityMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "media.hls.worker.source-locality-mode must not be blank; allowed values: AUTO, LOCAL_FIRST_ONLY, CLOUD_ONLY, ALL."
            );
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return HlsWorkerSourceLocalityMode.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Unsupported media.hls.worker.source-locality-mode '" + raw
                            + "'; allowed values: AUTO, LOCAL_FIRST_ONLY, CLOUD_ONLY, ALL.",
                    ex
            );
        }
    }

    public HlsWorkerSourceLocalityFilter resolveFilter(boolean localFirstEnabled) {
        return switch (this) {
            case AUTO -> localFirstEnabled
                    ? HlsWorkerSourceLocalityFilter.onlyProvider(LocalFirstSourceStorageProperties.PROVIDER_ID)
                    : HlsWorkerSourceLocalityFilter.excludingProvider(LocalFirstSourceStorageProperties.PROVIDER_ID);
            case LOCAL_FIRST_ONLY -> {
                if (!localFirstEnabled) {
                    throw new IllegalStateException(
                            "media.hls.worker.source-locality-mode=LOCAL_FIRST_ONLY requires media.hls.local-first.enabled=true."
                    );
                }
                yield HlsWorkerSourceLocalityFilter.onlyProvider(LocalFirstSourceStorageProperties.PROVIDER_ID);
            }
            case CLOUD_ONLY -> HlsWorkerSourceLocalityFilter.excludingProvider(
                    LocalFirstSourceStorageProperties.PROVIDER_ID
            );
            case ALL -> {
                if (!localFirstEnabled) {
                    throw new IllegalStateException(
                            "media.hls.worker.source-locality-mode=ALL requires media.hls.local-first.enabled=true "
                                    + "so workers without local-source capability cannot claim local-source jobs."
                    );
                }
                yield HlsWorkerSourceLocalityFilter.any();
            }
        };
    }

    public String effectiveLabel(boolean localFirstEnabled) {
        return switch (this) {
            case AUTO -> localFirstEnabled ? "AUTO(LOCAL_FIRST_ONLY)" : "AUTO(CLOUD_ONLY)";
            default -> name();
        };
    }
}
