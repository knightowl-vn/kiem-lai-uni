package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.ActiveIncrementalJobView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.DeliveryRecoveryAssessmentView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalStatusView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.ProtectedRollbackOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.RecordedStorageSummaryView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.RollbackCandidateView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.TierReuseEligibilityView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenRequestedRenditions;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Screen application orchestrator exposing OPT04B incremental HLS rendition management,
 * remote availability inspection, bounded storage reporting, explicit delivery recovery,
 * job cancellation, and protected rollback strictly scoped to a {@link ScreenEntry}.
 *
 * <p>Performance &amp; Transaction Design:
 * <ul>
 *   <li>Class-level methods are intentionally non-transactional so bounded remote verification
 *       ({@code verifyRemoteObjects=true}) never holds database connections or row locks.</li>
 *   <li>Default page render and polling pass {@code verifyRemoteObjects=false} (zero remote R2 scans).</li>
 *   <li>All mutating actions fail closed when {@code media.hls.incremental-renditions.enabled=false},
 *       when the title/entry is {@code ARCHIVED}, or when the entry has no attached video asset.</li>
 * </ul>
 */
@Service
public class ManageScreenEntryIncrementalHlsUseCase {

    public static final String RECOMMENDED_ENCODING_PROFILE = "efficient-h264-v1";
    private static final String DEFAULT_LEGACY_PROFILE = "compat-h264-v1";

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenIncrementalHlsPort incrementalHlsPort;
    private final ScreenLocalFirstSourcePort localFirstSourcePort;
    private final String defaultEncodingProfile;

    @Autowired
    public ManageScreenEntryIncrementalHlsUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenIncrementalHlsPort incrementalHlsPort,
            @Autowired(required = false) ScreenLocalFirstSourcePort localFirstSourcePort,
            @Value("${media.hls.packaging.profile:compat-h264-v1}") String defaultEncodingProfile
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.incrementalHlsPort = Objects.requireNonNull(incrementalHlsPort, "incrementalHlsPort cannot be null.");
        this.localFirstSourcePort = localFirstSourcePort;
        this.defaultEncodingProfile = (defaultEncodingProfile != null && !defaultEncodingProfile.isBlank())
                ? defaultEncodingProfile.trim().toLowerCase(Locale.ROOT)
                : DEFAULT_LEGACY_PROFILE;
    }

    public ManageScreenEntryIncrementalHlsUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenIncrementalHlsPort incrementalHlsPort,
            ScreenLocalFirstSourcePort localFirstSourcePort
    ) {
        this(titleRepository, entryRepository, audioTrackRepository, incrementalHlsPort, localFirstSourcePort, DEFAULT_LEGACY_PROFILE);
    }

    public EntryIncrementalHlsStatusView getStatus(UUID titleId, UUID entryId, boolean verifyRemoteObjects) {
        EntryContext ctx = loadEntryContext(titleId, entryId);
        boolean localFirstEnabled = localFirstSourcePort != null && localFirstSourcePort.isLocalFirstEnabled();
        boolean featureEnabled = incrementalHlsPort.isIncrementalRenditionsEnabled();

        String publicWatchUrl = (ctx.titleStatus() == ScreenPublicationStatus.PUBLISHED
                && ctx.entryStatus() == ScreenPublicationStatus.PUBLISHED
                && ctx.titleSlug() != null && !ctx.titleSlug().isBlank()
                && ctx.entrySlug() != null && !ctx.entrySlug().isBlank())
                ? ("/screen/" + ctx.titleSlug() + "/watch/" + ctx.entrySlug())
                : null;

        if (ctx.videoMediaAssetId() == null) {
            return new EntryIncrementalHlsStatusView(
                    ctx.titleId(),
                    ctx.entryId(),
                    null,
                    ctx.titleStatus().name(),
                    ctx.entryStatus().name(),
                    false,
                    featureEnabled,
                    localFirstEnabled,
                    false,
                    null,
                    false,
                    defaultEncodingProfile,
                    RECOMMENDED_ENCODING_PROFILE,
                    ctx.activeAudioTrackCount(),
                    null,
                    null,
                    false,
                    null,
                    null,
                    null,
                    defaultEncodingProfile,
                    null,
                    null,
                    List.of(),
                    List.of("2160p", "1080p", "720p"),
                    List.of(),
                    null,
                    Map.of(),
                    null,
                    null,
                    new DeliveryRecoveryAssessmentView(
                            "NONE",
                            null,
                            "NOT_CHECKED",
                            "NO_DELIVERY_MEDIA_YET",
                            false,
                            false,
                            false,
                            List.of(),
                            0,
                            0,
                            "NO_VIDEO_ATTACHED",
                            "Tập phim chưa gắn video gốc."
                    ),
                    List.of(),
                    null,
                    null,
                    null,
                    ctx.entryDurationSeconds(),
                    publicWatchUrl
            );
        }

        // Only verify remote objects when the feature is enabled and explicitly requested
        boolean effectiveVerifyRemote = verifyRemoteObjects && featureEnabled;
        IncrementalStatusView status = incrementalHlsPort.getIncrementalRenditionStatus(
                ctx.videoMediaAssetId(), effectiveVerifyRemote
        );

        boolean videoIsLocalFirst = false;
        String localSourceFilename = null;
        String localSourceRelativePath = null;
        Long localSourceSizeBytes = null;
        boolean localSourceAvailable = false;
        if (localFirstSourcePort != null) {
            Optional<LocalFirstAssetSnapshot> localSnap =
                    localFirstSourcePort.inspectLocalFirstAsset(ctx.videoMediaAssetId());
            if (localSnap.isPresent()) {
                videoIsLocalFirst = true;
                localSourceFilename = localSnap.get().originalFilename();
                localSourceRelativePath = localSnap.get().relativePath();
                localSourceSizeBytes = localSnap.get().sizeBytes() > 0 ? localSnap.get().sizeBytes() : null;
                localSourceAvailable = localFirstEnabled
                        && localSnap.get().relativePath() != null
                        && !localSnap.get().relativePath().isBlank()
                        && localSnap.get().physicallyAccessible();
            }
        }

        return new EntryIncrementalHlsStatusView(
                ctx.titleId(),
                ctx.entryId(),
                ctx.videoMediaAssetId(),
                ctx.titleStatus().name(),
                ctx.entryStatus().name(),
                true,
                status.incrementalFeatureEnabled(),
                localFirstEnabled,
                videoIsLocalFirst,
                localSourceFilename,
                localSourceAvailable,
                defaultEncodingProfile,
                RECOMMENDED_ENCODING_PROFILE,
                ctx.activeAudioTrackCount(),
                status.sourceVersionId(),
                status.sourceVersionNumber(),
                status.sourceIdentityVerified(),
                status.activeVideoPackageId(),
                status.activeVideoPackageVersion(),
                status.activeStorageLayout(),
                status.encodingProfile(),
                status.effectiveSegmentDurationSeconds(),
                status.effectiveX264Preset(),
                status.currentAvailableTiers(),
                status.missingStandardTiers(),
                status.tierEligibilities(),
                status.activeJob(),
                status.estimatedAdditionalBytesByMissingTier(),
                status.additionalStorageEstimateBasis(),
                status.recordedStorageReport(),
                status.recoveryAssessment(),
                status.rollbackCandidates(),
                status.controlledConflictOrRecoveryReason(),
                localSourceRelativePath,
                localSourceSizeBytes,
                ctx.entryDurationSeconds(),
                publicWatchUrl
        );
    }

    public IncrementalJobRequestOutcomeView requestInitialImmutablePublication(
            UUID titleId,
            UUID entryId,
            List<String> selectedRenditions,
            String encodingProfile,
            String idempotencyKey
    ) {
        requireFeatureEnabled();
        EntryContext ctx = requireMutableAttachedVideoContext(titleId, entryId);
        List<String> canonicalTiers = requireValidRenditions(selectedRenditions);
        String normalizedProfile = normalizeEncodingProfileOrNull(encodingProfile);
        return incrementalHlsPort.requestInitialImmutablePublication(
                ctx.videoMediaAssetId(),
                canonicalTiers,
                normalizedProfile,
                idempotencyKey
        );
    }

    public IncrementalJobRequestOutcomeView requestAddMissingRenditions(
            UUID titleId,
            UUID entryId,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            List<String> requestedAdditions,
            String idempotencyKey
    ) {
        requireFeatureEnabled();
        EntryContext ctx = requireMutableAttachedVideoContext(titleId, entryId);
        if (expectedActiveVideoPackageId == null) {
            throw new IllegalArgumentException("Thiếu mã gói video đang hoạt động (expectedActiveVideoPackageId).");
        }
        List<String> canonicalAdditions = requireValidRenditions(requestedAdditions);
        return incrementalHlsPort.requestAddMissingRenditions(
                ctx.videoMediaAssetId(),
                expectedActiveVideoPackageId,
                expectedActiveVideoPackageVersion,
                canonicalAdditions,
                idempotencyKey
        );
    }

    public IncrementalJobRequestOutcomeView requestExplicitDeliveryRecovery(
            UUID titleId,
            UUID entryId,
            UUID expectedSourceVersionId,
            List<String> targetRenditions,
            String encodingProfile,
            String idempotencyKey
    ) {
        requireFeatureEnabled();
        EntryContext ctx = requireMutableAttachedVideoContext(titleId, entryId);
        if (expectedSourceVersionId == null) {
            throw new IllegalArgumentException("Thiếu mã phiên bản nguồn (expectedSourceVersionId).");
        }
        List<String> canonicalTiers = requireValidRenditions(targetRenditions);
        String normalizedProfile = normalizeEncodingProfileOrNull(encodingProfile);
        return incrementalHlsPort.requestExplicitDeliveryRecovery(
                ctx.videoMediaAssetId(),
                expectedSourceVersionId,
                canonicalTiers,
                normalizedProfile,
                idempotencyKey
        );
    }

    public ProtectedRollbackOutcomeView executeProtectedRollback(
            UUID titleId,
            UUID entryId,
            UUID targetRollbackPackageId,
            UUID expectedCurrentActivePackageId
    ) {
        requireFeatureEnabled();
        EntryContext ctx = requireMutableAttachedVideoContext(titleId, entryId);
        if (targetRollbackPackageId == null || expectedCurrentActivePackageId == null) {
            throw new IllegalArgumentException("Thiếu thông tin gói mục tiêu hoặc gói đang hoạt động để khôi phục.");
        }
        return incrementalHlsPort.executeProtectedRollback(
                ctx.videoMediaAssetId(),
                targetRollbackPackageId,
                expectedCurrentActivePackageId
        );
    }

    public boolean cancelActiveJob(UUID titleId, UUID entryId, UUID jobId, String reason) {
        requireFeatureEnabled();
        EntryContext ctx = requireMutableAttachedVideoContext(titleId, entryId);
        if (jobId == null) {
            throw new IllegalArgumentException("Thiếu mã tác vụ cần hủy.");
        }
        return incrementalHlsPort.cancelActiveIncrementalJob(ctx.videoMediaAssetId(), jobId, reason);
    }

    private void requireFeatureEnabled() {
        if (!incrementalHlsPort.isIncrementalRenditionsEnabled()) {
            throw new ScreenIncrementalHlsDisabledException(
                    "Tính năng quản lý chất lượng HLS bổ sung (incremental renditions) hiện đang tắt trên máy chủ."
            );
        }
    }

    private EntryContext requireMutableAttachedVideoContext(UUID titleId, UUID entryId) {
        EntryContext ctx = loadEntryContext(titleId, entryId);
        if (ctx.titleStatus() == ScreenPublicationStatus.ARCHIVED
                || ctx.entryStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new ScreenIncrementalHlsConflictException(
                    "ENTRY_ARCHIVED",
                    "Không thể thay đổi gói HLS trên tập phim hoặc tựa phim đã lưu trữ (ARCHIVED)."
            );
        }
        if (ctx.videoMediaAssetId() == null) {
            throw new ScreenEntryVideoNotAttachedException(entryId);
        }
        return ctx;
    }

    private EntryContext loadEntryContext(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        ScreenTitle title = titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(entryId);
        int activeAudioCount = (int) tracks.stream()
                .filter(t -> t != null && t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED)
                .count();
        return new EntryContext(
                titleId,
                entryId,
                title.getStatus(),
                entry.getStatus(),
                title.getSlug(),
                entry.getSlug(),
                entry.getDurationSeconds(),
                entry.getVideoMediaAssetId(),
                activeAudioCount
        );
    }

    private static List<String> requireValidRenditions(List<String> renditions) {
        if (renditions == null || renditions.isEmpty()) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    "Vui lòng chọn ít nhất 1 mức chất lượng video (2160p, 1080p hoặc 720p).",
                    List.of(),
                    ScreenRequestedRenditions.CANONICAL_DESCENDING_ORDER
            );
        }
        try {
            String csv = ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(renditions);
            List<String> canonical = ScreenRequestedRenditions.toCanonicalListOrNull(csv);
            if (canonical == null || canonical.isEmpty()) {
                throw new IllegalArgumentException("Danh sách chất lượng không được rỗng.");
            }
            return canonical;
        } catch (IllegalArgumentException ex) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    ex.getMessage(),
                    renditions,
                    ScreenRequestedRenditions.CANONICAL_DESCENDING_ORDER,
                    ex
            );
        }
    }

    private static String normalizeEncodingProfileOrNull(String rawProfile) {
        if (rawProfile == null || rawProfile.isBlank()) {
            return null;
        }
        String normalized = rawProfile.trim().toLowerCase(Locale.ROOT);
        if (!"efficient-h264-v1".equals(normalized) && !"compat-h264-v1".equals(normalized)) {
            throw new IllegalArgumentException(
                    "Chế độ mã hóa không được hỗ trợ: " + rawProfile + ". Hỗ trợ: efficient-h264-v1, compat-h264-v1."
            );
        }
        return normalized;
    }

    private record EntryContext(
            UUID titleId,
            UUID entryId,
            ScreenPublicationStatus titleStatus,
            ScreenPublicationStatus entryStatus,
            String titleSlug,
            String entrySlug,
            Long entryDurationSeconds,
            UUID videoMediaAssetId,
            int activeAudioTrackCount
    ) {
    }

    public record EntryIncrementalHlsStatusView(
            UUID titleId,
            UUID entryId,
            UUID videoMediaAssetId,
            String titleStatus,
            String entryStatus,
            boolean hasVideo,
            boolean incrementalFeatureEnabled,
            boolean localFirstEnabled,
            boolean videoIsLocalFirst,
            String localSourceFilename,
            boolean localSourceAvailable,
            String defaultEncodingProfile,
            String recommendedEncodingProfile,
            int activeAudioTrackCount,
            UUID sourceVersionId,
            Integer sourceVersionNumber,
            boolean sourceIdentityVerified,
            UUID activeVideoPackageId,
            Long activeVideoPackageVersion,
            String activeStorageLayout,
            String encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            List<String> currentAvailableTiers,
            List<String> missingStandardTiers,
            List<TierReuseEligibilityView> tierEligibilities,
            ActiveIncrementalJobView activeJob,
            Map<String, Long> estimatedAdditionalBytesByMissingTier,
            String additionalStorageEstimateBasis,
            RecordedStorageSummaryView recordedStorageReport,
            DeliveryRecoveryAssessmentView recoveryAssessment,
            List<RollbackCandidateView> rollbackCandidates,
            String controlledConflictOrRecoveryReason,
            String localSourceRelativePath,
            Long localSourceSizeBytes,
            Long entryDurationSeconds,
            String publicWatchUrl
    ) {
        public EntryIncrementalHlsStatusView(
                UUID titleId,
                UUID entryId,
                UUID videoMediaAssetId,
                String titleStatus,
                String entryStatus,
                boolean hasVideo,
                boolean incrementalFeatureEnabled,
                boolean localFirstEnabled,
                boolean videoIsLocalFirst,
                String localSourceFilename,
                boolean localSourceAvailable,
                String defaultEncodingProfile,
                String recommendedEncodingProfile,
                int activeAudioTrackCount,
                UUID sourceVersionId,
                Integer sourceVersionNumber,
                boolean sourceIdentityVerified,
                UUID activeVideoPackageId,
                Long activeVideoPackageVersion,
                String activeStorageLayout,
                String encodingProfile,
                Integer effectiveSegmentDurationSeconds,
                String effectiveX264Preset,
                List<String> currentAvailableTiers,
                List<String> missingStandardTiers,
                List<TierReuseEligibilityView> tierEligibilities,
                ActiveIncrementalJobView activeJob,
                Map<String, Long> estimatedAdditionalBytesByMissingTier,
                String additionalStorageEstimateBasis,
                RecordedStorageSummaryView recordedStorageReport,
                DeliveryRecoveryAssessmentView recoveryAssessment,
                List<RollbackCandidateView> rollbackCandidates,
                String controlledConflictOrRecoveryReason
        ) {
            this(
                    titleId, entryId, videoMediaAssetId, titleStatus, entryStatus, hasVideo,
                    incrementalFeatureEnabled, localFirstEnabled, videoIsLocalFirst,
                    localSourceFilename, localSourceAvailable, defaultEncodingProfile,
                    recommendedEncodingProfile, activeAudioTrackCount, sourceVersionId,
                    sourceVersionNumber, sourceIdentityVerified, activeVideoPackageId,
                    activeVideoPackageVersion, activeStorageLayout, encodingProfile,
                    effectiveSegmentDurationSeconds, effectiveX264Preset, currentAvailableTiers,
                    missingStandardTiers, tierEligibilities, activeJob,
                    estimatedAdditionalBytesByMissingTier, additionalStorageEstimateBasis,
                    recordedStorageReport, recoveryAssessment, rollbackCandidates,
                    controlledConflictOrRecoveryReason, null, null, null, null
            );
        }
    }
}
