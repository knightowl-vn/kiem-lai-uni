package com.universe.media.application.hls;

import com.universe.media.domain.StorageProviderId;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Provider-neutral source-locality claim filter restricting which {@code media_asset_versions.storage_provider_id}
 * values an HLS packaging worker is permitted to claim and mutate (MS-08 CP05-A / AUD-12).
 *
 * <p>Evaluated both at the lock-free candidate selection boundary (preventing starvation of eligible
 * jobs behind ineligible ones) and again under InnoDB row locks inside the claim transaction
 * before any lease, attempt-count, or cancellation mutation.
 */
public final class HlsWorkerSourceLocalityFilter {

    public enum MatchMode {
        ANY,
        INCLUDE_ONLY,
        EXCLUDE
    }

    public static final String DEFAULT_STORAGE_ROOT_ID = "primary-library";

    private static final HlsWorkerSourceLocalityFilter ANY_INSTANCE =
            new HlsWorkerSourceLocalityFilter(MatchMode.ANY, Set.of(), null);

    private final MatchMode matchMode;
    private final Set<StorageProviderId> providerIds;
    private final Set<String> providerValues;
    private final String requiredStorageRootId;

    private HlsWorkerSourceLocalityFilter(
            MatchMode matchMode,
            Set<StorageProviderId> providerIds,
            String requiredStorageRootId
    ) {
        this.matchMode = Objects.requireNonNull(matchMode, "matchMode cannot be null.");
        Set<StorageProviderId> copy = new LinkedHashSet<>();
        Set<String> values = new LinkedHashSet<>();
        for (StorageProviderId providerId : providerIds) {
            StorageProviderId nonNull = Objects.requireNonNull(providerId, "providerId element cannot be null.");
            copy.add(nonNull);
            values.add(nonNull.value());
        }
        this.providerIds = Collections.unmodifiableSet(copy);
        this.providerValues = Collections.unmodifiableSet(values);
        this.requiredStorageRootId = normalizeStorageRootId(requiredStorageRootId);
    }

    public static String normalizeStorageRootId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw new IllegalArgumentException("storageRootId cannot exceed 64 characters.");
        }
        return trimmed;
    }

    public HlsWorkerSourceLocalityFilter withStorageRootId(String storageRootId) {
        return new HlsWorkerSourceLocalityFilter(this.matchMode, this.providerIds, storageRootId);
    }

    public static HlsWorkerSourceLocalityFilter any() {
        return ANY_INSTANCE;
    }

    public static HlsWorkerSourceLocalityFilter onlyProvider(StorageProviderId providerId) {
        Objects.requireNonNull(providerId, "providerId cannot be null.");
        return onlyProviders(Set.of(providerId));
    }

    public static HlsWorkerSourceLocalityFilter onlyProviders(Set<StorageProviderId> allowedProviders) {
        Objects.requireNonNull(allowedProviders, "allowedProviders cannot be null.");
        if (allowedProviders.isEmpty()) {
            throw new IllegalArgumentException("allowedProviders cannot be empty.");
        }
        return new HlsWorkerSourceLocalityFilter(MatchMode.INCLUDE_ONLY, allowedProviders, null);
    }

    public static HlsWorkerSourceLocalityFilter excludingProvider(StorageProviderId providerId) {
        Objects.requireNonNull(providerId, "providerId cannot be null.");
        return excludingProviders(Set.of(providerId));
    }

    public static HlsWorkerSourceLocalityFilter excludingProviders(Set<StorageProviderId> excludedProviders) {
        Objects.requireNonNull(excludedProviders, "excludedProviders cannot be null.");
        if (excludedProviders.isEmpty()) {
            throw new IllegalArgumentException("excludedProviders cannot be empty.");
        }
        return new HlsWorkerSourceLocalityFilter(MatchMode.EXCLUDE, excludedProviders, null);
    }

    public MatchMode matchMode() {
        return matchMode;
    }

    public String requiredStorageRootId() {
        return requiredStorageRootId;
    }

    public boolean isRestricted() {
        return matchMode != MatchMode.ANY || requiredStorageRootId != null;
    }

    public boolean matchesStorageRoot(String jobTargetStorageRootId) {
        String normalizedJobRoot = normalizeStorageRootId(jobTargetStorageRootId);
        if (requiredStorageRootId == null) {
            return normalizedJobRoot == null || DEFAULT_STORAGE_ROOT_ID.equalsIgnoreCase(normalizedJobRoot);
        }
        if (normalizedJobRoot == null) {
            return DEFAULT_STORAGE_ROOT_ID.equalsIgnoreCase(requiredStorageRootId);
        }
        return requiredStorageRootId.equalsIgnoreCase(normalizedJobRoot);
    }

    public Set<StorageProviderId> providerIds() {
        return providerIds;
    }

    public Set<String> providerValues() {
        return providerValues;
    }

    public boolean matches(StorageProviderId sourceProviderId) {
        if (matchMode == MatchMode.ANY) {
            return true;
        }
        if (sourceProviderId == null) {
            return false;
        }
        return switch (matchMode) {
            case ANY -> true;
            case INCLUDE_ONLY -> providerIds.contains(sourceProviderId);
            case EXCLUDE -> !providerIds.contains(sourceProviderId);
        };
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof HlsWorkerSourceLocalityFilter that)) {
            return false;
        }
        return matchMode == that.matchMode
                && providerIds.equals(that.providerIds)
                && Objects.equals(requiredStorageRootId, that.requiredStorageRootId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(matchMode, providerIds, requiredStorageRootId);
    }

    @Override
    public String toString() {
        return "HlsWorkerSourceLocalityFilter{"
                + "matchMode=" + matchMode
                + ", providerValues=" + providerValues
                + ", requiredStorageRootId=" + requiredStorageRootId
                + '}';
    }
}
