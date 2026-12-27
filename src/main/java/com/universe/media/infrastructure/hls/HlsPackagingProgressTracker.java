package com.universe.media.infrastructure.hls;

import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Thread-safe progress coalescer combining FFmpeg {@code -progress pipe:1} samples,
 * warmup-gated EWMA video-encode ETA estimation, and observed concurrent spool upload telemetry
 * into bounded {@link HlsPackagingProgressSnapshot} instances (CP06-E1 / Corrective01).
 *
 * <p><strong>Truthful Progress Invariants:</strong>
 * <ul>
 *   <li>{@code overallPercent} is strictly {@code null} whenever no defensible total-work ratio
 *       exists (never uses invented fixed phase weights such as 82%/88%/90%/95%/99%).
 *       {@code 100%} is reserved strictly for terminal {@link HlsPackagingProgressPhase#COMPLETED}.</li>
 *   <li>{@code encodePercent} reports only measured video encoding progress
 *       ({@code encodedSeconds / totalDurationSeconds}).</li>
 *   <li>Per-tier {@code completedSegments} reports ONLY observed finalized segments (from spool
 *       observation); when unobserved (batch mode), it stays {@code null} rather than fabricating
 *       an estimate from {@code encodedSeconds / segmentDuration}.</li>
 *   <li>{@code etaSeconds} is strictly video-encode remaining ETA and returns {@code null} during
 *       warmup, when speed is unmeasurable, or when encoded media time stagnates.</li>
 * </ul>
 */
public final class HlsPackagingProgressTracker {

    private final List<String> requestedRenditions;
    private final Consumer<HlsPackagingProgressSnapshot> snapshotSink;
    private final LongSupplier wallClockMillis;
    private final FfmpegProgressParser ffmpegParser;

    private HlsPackagingProgressPhase phase = HlsPackagingProgressPhase.PROBING_SOURCE;
    private Double totalDurationSeconds = null;
    private Double encodedSeconds = null;
    private Integer encodePercent = null;
    private Double encodeSpeed = null;
    private Double encodeFps = null;
    private Long encodeProgressUpdatedAtEpochMs = null;
    private boolean videoEncodeEnded = false;
    private EwmaEtaEstimator etaEstimator = null;

    private List<String> activeTierIds = List.of();
    private boolean hasObservedSpoolSegments = false;
    private Map<String, Integer> observedFinalizedSegmentsByTier = Map.of();
    private Map<String, Integer> uploadedSegmentsByTier = Map.of();
    private int uploadedFiles = 0;
    private long uploadedBytes = 0L;
    private int spoolPendingFiles = 0;
    private long spoolPendingBytes = 0L;
    private int inFlightUploads = 0;
    private boolean sourceFenced = false;
    private String detailStage = null;
    private boolean checkpointRetained = false;
    private String failedPhase = null;

    public HlsPackagingProgressTracker(
            List<String> requestedRenditions,
            Consumer<HlsPackagingProgressSnapshot> snapshotSink
    ) {
        this(requestedRenditions, snapshotSink, System::currentTimeMillis);
    }

    public HlsPackagingProgressTracker(
            List<String> requestedRenditions,
            Consumer<HlsPackagingProgressSnapshot> snapshotSink,
            LongSupplier wallClockMillis
    ) {
        this.requestedRenditions = requestedRenditions != null ? List.copyOf(requestedRenditions) : List.of();
        this.snapshotSink = Objects.requireNonNull(snapshotSink, "snapshotSink cannot be null.");
        this.wallClockMillis = Objects.requireNonNull(wallClockMillis, "wallClockMillis cannot be null.");
        this.ffmpegParser = new FfmpegProgressParser(this::onFfmpegSample);
    }

    public synchronized void markCheckingStorage() {
        this.phase = HlsPackagingProgressPhase.PROBING_SOURCE;
        this.detailStage = "CHECKING_STORAGE";
        this.failedPhase = null;
        emit();
    }

    public synchronized void markProbingSource() {
        this.phase = HlsPackagingProgressPhase.PROBING_SOURCE;
        this.detailStage = null;
        this.failedPhase = null;
        emit();
    }

    public synchronized void markEncodeCompleteAwaitingUpload(double totalDurationSeconds, List<String> tierIds) {
        long nowMs = wallClockMillis.getAsLong();
        this.phase = HlsPackagingProgressPhase.UPLOADING_VIDEO;
        this.detailStage = "ENCODE_COMPLETE_AWAITING_UPLOAD";
        this.totalDurationSeconds = (Double.isFinite(totalDurationSeconds) && totalDurationSeconds > 0.0)
                ? totalDurationSeconds
                : this.totalDurationSeconds;
        this.encodedSeconds = this.totalDurationSeconds != null ? this.totalDurationSeconds : this.encodedSeconds;
        this.encodePercent = 100;
        this.videoEncodeEnded = true;
        this.encodeProgressUpdatedAtEpochMs = nowMs;
        if (tierIds != null && !tierIds.isEmpty()) {
            this.activeTierIds = List.copyOf(tierIds);
        }
        this.checkpointRetained = true;
        emit();
    }

    public synchronized void markRetryingUploadFromCheckpoint(double totalDurationSeconds, List<String> tierIds) {
        long nowMs = wallClockMillis.getAsLong();
        this.phase = HlsPackagingProgressPhase.UPLOADING_VIDEO;
        this.detailStage = "RETRYING_UPLOAD_FROM_CHECKPOINT";
        this.totalDurationSeconds = (Double.isFinite(totalDurationSeconds) && totalDurationSeconds > 0.0)
                ? totalDurationSeconds
                : this.totalDurationSeconds;
        this.encodedSeconds = this.totalDurationSeconds != null ? this.totalDurationSeconds : this.encodedSeconds;
        this.encodePercent = 100;
        this.videoEncodeEnded = true;
        this.encodeProgressUpdatedAtEpochMs = nowMs;
        if (tierIds != null && !tierIds.isEmpty()) {
            this.activeTierIds = List.copyOf(tierIds);
        }
        this.checkpointRetained = true;
        this.failedPhase = null;
        emit();
    }

    public synchronized void markUploadFailedCheckpointRetained(String failedPhaseName) {
        this.detailStage = "UPLOAD_FAILED_CHECKPOINT_RETAINED";
        this.checkpointRetained = true;
        this.failedPhase = (failedPhaseName != null && !failedPhaseName.isBlank()) ? failedPhaseName.trim() : this.phase.name();
        emit();
    }

    public synchronized void beginVideoEncode(
            double totalDurationSeconds,
            List<String> tierIds
    ) {
        long nowMs = wallClockMillis.getAsLong();
        this.phase = HlsPackagingProgressPhase.ENCODING_VIDEO;
        this.detailStage = null;
        this.checkpointRetained = false;
        this.failedPhase = null;
        this.totalDurationSeconds = (Double.isFinite(totalDurationSeconds) && totalDurationSeconds > 0.0)
                ? totalDurationSeconds
                : null;
        this.activeTierIds = tierIds != null ? List.copyOf(tierIds) : List.of();
        this.encodedSeconds = 0.0;
        this.encodePercent = 0;
        this.videoEncodeEnded = false;
        this.encodeProgressUpdatedAtEpochMs = nowMs;
        this.etaEstimator = this.totalDurationSeconds != null
                ? new EwmaEtaEstimator(this.totalDurationSeconds, nowMs)
                : null;
        emit();
    }

    public void acceptFfmpegProgressLine(String line) {
        ffmpegParser.acceptLine(line);
    }

    public synchronized void onSpoolMetrics(BoundedHlsSpoolUploader.SpoolMetricsSnapshot metrics) {
        if (metrics == null) {
            return;
        }
        this.uploadedFiles = Math.max(0, metrics.uploadedFiles());
        this.uploadedBytes = Math.max(0L, metrics.uploadedBytes());
        this.spoolPendingFiles = Math.max(0, metrics.pendingQueueSize());
        this.spoolPendingBytes = Math.max(0L, metrics.currentScratchBytes());
        this.inFlightUploads = Math.max(0, metrics.inFlightUploads());
        this.uploadedSegmentsByTier = metrics.uploadedSegmentsByTier() != null
                ? new LinkedHashMap<>(metrics.uploadedSegmentsByTier())
                : Map.of();
        Map<String, Integer> finalized = metrics.finalizedSegmentsByTier();
        if (finalized != null && !finalized.isEmpty()) {
            this.hasObservedSpoolSegments = true;
            this.observedFinalizedSegmentsByTier = new LinkedHashMap<>(finalized);
        } else if (!this.uploadedSegmentsByTier.isEmpty()) {
            this.hasObservedSpoolSegments = true;
            this.observedFinalizedSegmentsByTier = new LinkedHashMap<>(this.uploadedSegmentsByTier);
        }
        emit();
    }

    public synchronized void markUploadingVideo() {
        this.phase = HlsPackagingProgressPhase.UPLOADING_VIDEO;
        if (!"RETRYING_UPLOAD_FROM_CHECKPOINT".equals(this.detailStage)
                && !"ENCODE_COMPLETE_AWAITING_UPLOAD".equals(this.detailStage)) {
            this.detailStage = null;
        }
        emit();
    }

    /**
     * Records real, observed per-object batch upload progress (e.g. immutable rendition upload to R2).
     * Never fabricates overall job percentages; exposes exact uploaded/remaining files and bytes
     * through the existing bounded V107 snapshot fields.
     */
    public synchronized void recordBatchUploadProgress(
            int uploadedFiles,
            long uploadedBytes,
            int remainingFiles,
            long remainingBytes,
            String activeTierId,
            int tierUploadedSegments,
            Integer tierTotalSegments
    ) {
        this.phase = HlsPackagingProgressPhase.UPLOADING_VIDEO;
        this.uploadedFiles = Math.max(0, uploadedFiles);
        this.uploadedBytes = Math.max(0L, uploadedBytes);
        this.spoolPendingFiles = Math.max(0, remainingFiles);
        this.spoolPendingBytes = Math.max(0L, remainingBytes);
        this.inFlightUploads = remainingFiles > 0 ? 1 : 0;
        if (activeTierId != null && !activeTierId.isBlank()) {
            Map<String, Integer> nextUploaded = new LinkedHashMap<>(this.uploadedSegmentsByTier);
            nextUploaded.put(activeTierId, Math.max(0, tierUploadedSegments));
            this.uploadedSegmentsByTier = nextUploaded;
            if (tierTotalSegments != null && tierTotalSegments >= 0) {
                Map<String, Integer> nextObserved = new LinkedHashMap<>(this.observedFinalizedSegmentsByTier);
                nextObserved.put(activeTierId, Math.max(tierUploadedSegments, tierTotalSegments));
                this.observedFinalizedSegmentsByTier = nextObserved;
                this.hasObservedSpoolSegments = true;
            }
        }
        emit();
    }

    public synchronized void markVerifyingVideo(boolean sourceFenced) {
        this.phase = HlsPackagingProgressPhase.VERIFYING_VIDEO;
        this.sourceFenced = sourceFenced;
        this.detailStage = null;
        emit();
    }

    public synchronized void markProcessingAudio() {
        this.phase = HlsPackagingProgressPhase.PROCESSING_AUDIO;
        this.detailStage = null;
        emit();
    }

    public synchronized void markFinalizing() {
        this.phase = HlsPackagingProgressPhase.FINALIZING;
        this.detailStage = null;
        emit();
    }

    public synchronized HlsPackagingProgressSnapshot currentSnapshot() {
        long nowMs = wallClockMillis.getAsLong();
        Integer overallPct = computeTruthfulOverallPercent();
        Long effectiveEta = (phase == HlsPackagingProgressPhase.ENCODING_VIDEO && !videoEncodeEnded && etaEstimator != null)
                ? etaEstimator.currentEtaIfFresh(nowMs)
                : null;
        List<HlsPackagingProgressSnapshot.TierProgress> tierList = buildTierProgressList();
        return new HlsPackagingProgressSnapshot(
                HlsPackagingProgressSnapshot.CURRENT_SCHEMA_VERSION,
                phase,
                overallPct,
                encodePercent,
                encodedSeconds,
                totalDurationSeconds,
                encodeSpeed,
                encodeFps,
                effectiveEta,
                requestedRenditions,
                tierList,
                uploadedFiles,
                uploadedBytes,
                spoolPendingFiles,
                spoolPendingBytes,
                inFlightUploads,
                sourceFenced,
                nowMs,
                encodeProgressUpdatedAtEpochMs,
                detailStage,
                checkpointRetained,
                failedPhase
        );
    }

    private synchronized void onFfmpegSample(FfmpegProgressParser.FfmpegProgressSample sample) {
        if (sample == null || phase != HlsPackagingProgressPhase.ENCODING_VIDEO) {
            return;
        }
        long nowMs = wallClockMillis.getAsLong();
        double prevEncoded = this.encodedSeconds != null ? this.encodedSeconds : 0.0;
        double encSec = sample.encodedSeconds();
        if (totalDurationSeconds != null && encSec > totalDurationSeconds) {
            encSec = totalDurationSeconds;
        }
        if (encSec > prevEncoded) {
            this.encodeProgressUpdatedAtEpochMs = nowMs;
        }
        this.encodedSeconds = encSec;
        if (sample.fps() != null) {
            this.encodeFps = sample.fps();
        }
        if (sample.speedX() != null) {
            this.encodeSpeed = sample.speedX();
        }
        if (sample.ended()) {
            this.videoEncodeEnded = true;
            this.encodeProgressUpdatedAtEpochMs = nowMs;
        }
        if (totalDurationSeconds != null && totalDurationSeconds > 0.0) {
            int rawPct = (int) Math.floor((encSec / totalDurationSeconds) * 100.0);
            this.encodePercent = sample.ended() ? 100 : Math.max(0, Math.min(99, rawPct));
            if (etaEstimator != null && !sample.ended()) {
                etaEstimator.update(encSec, sample.speedX(), nowMs);
            }
        }
        emit();
    }

    private Integer computeTruthfulOverallPercent() {
        // 100% is reserved strictly for terminal COMPLETED after authoritative completion.
        // Non-terminal phases expose no fabricated overall-job percentage (null = indeterminate).
        return phase == HlsPackagingProgressPhase.COMPLETED ? 100 : null;
    }

    private List<HlsPackagingProgressSnapshot.TierProgress> buildTierProgressList() {
        List<String> ids = !activeTierIds.isEmpty() ? activeTierIds : requestedRenditions;
        if (ids.isEmpty()) {
            return List.of();
        }
        String tierState = switch (phase) {
            case ENCODING_VIDEO -> "ENCODING";
            case UPLOADING_VIDEO -> "UPLOADING";
            case VERIFYING_VIDEO -> "VERIFYING";
            case PROCESSING_AUDIO, FINALIZING, COMPLETED -> "DONE";
            default -> "PENDING";
        };
        List<HlsPackagingProgressSnapshot.TierProgress> out = new ArrayList<>(Math.min(3, ids.size()));
        for (int i = 0; i < ids.size() && i < HlsPackagingProgressSnapshot.MAX_TIERS; i++) {
            String id = ids.get(i);
            int upSegs = uploadedSegmentsByTier.getOrDefault(id, 0);
            Integer observedCompleted = hasObservedSpoolSegments
                    ? Math.max(upSegs, observedFinalizedSegmentsByTier.getOrDefault(id, 0))
                    : null;
            out.add(new HlsPackagingProgressSnapshot.TierProgress(id, observedCompleted, upSegs, tierState));
        }
        return Collections.unmodifiableList(out);
    }

    private void emit() {
        snapshotSink.accept(currentSnapshot());
    }
}
