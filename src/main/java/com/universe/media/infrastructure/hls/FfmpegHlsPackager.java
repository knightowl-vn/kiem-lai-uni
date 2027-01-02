package com.universe.media.infrastructure.hls;

import com.universe.media.domain.HlsEncodingProfile;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Infrastructure adapter invoking local {@code ffmpeg} to package an authorized local source
 * into adaptive H.264/AAC fMP4 HLS VOD output with at most one shared audio rendition.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.packaging", name = "enabled", havingValue = "true")
public class FfmpegHlsPackager {

    public record PackagingExecution(
            Path outputRoot,
            HlsLadderPlanner.HlsPackagingPlan plan,
            List<String> command,
            long elapsedMillis,
            String ffmpegDiagnostics
    ) {
    }

    public record AudioPackagingExecution(
            Path outputRoot,
            HlsLadderPlanner.AudioPackagingPlan plan,
            List<String> command,
            long elapsedMillis,
            String ffmpegDiagnostics
    ) {
    }

    private final String ffmpegExecutable;
    private final BoundedSubprocessRunner runner;
    private final int ffmpegThreads;
    private final Duration encodeTimeout;
    private final String x264Preset;
    private final HlsPackagingProperties packagingProperties;

    @Autowired
    public FfmpegHlsPackager(HlsPackagingProperties properties, BoundedSubprocessRunner runner) {
        this(
                Objects.requireNonNull(properties, "HlsPackagingProperties cannot be null.").ffmpegExecutable(),
                runner,
                properties.ffmpegThreads(),
                properties.encodeTimeout(),
                properties.x264Preset(),
                properties
        );
    }

    public FfmpegHlsPackager(
            String ffmpegExecutable,
            BoundedSubprocessRunner runner,
            int ffmpegThreads,
            Duration encodeTimeout,
            String x264Preset
    ) {
        this(ffmpegExecutable, runner, ffmpegThreads, encodeTimeout, x264Preset, null);
    }

    private FfmpegHlsPackager(
            String ffmpegExecutable,
            BoundedSubprocessRunner runner,
            int ffmpegThreads,
            Duration encodeTimeout,
            String x264Preset,
            HlsPackagingProperties packagingProperties
    ) {
        if (ffmpegExecutable == null || ffmpegExecutable.isBlank()) {
            throw new IllegalArgumentException("ffmpegExecutable cannot be blank.");
        }
        this.ffmpegExecutable = ffmpegExecutable.trim();
        this.runner = Objects.requireNonNull(runner, "runner cannot be null.");
        if (ffmpegThreads < 1 || ffmpegThreads > 32) {
            throw new IllegalArgumentException("ffmpegThreads must be in 1..32, got: " + ffmpegThreads);
        }
        this.ffmpegThreads = ffmpegThreads;
        if (encodeTimeout == null || encodeTimeout.isNegative() || encodeTimeout.isZero()) {
            throw new IllegalArgumentException("encodeTimeout must be strictly positive.");
        }
        this.encodeTimeout = encodeTimeout;
        if (x264Preset == null || x264Preset.isBlank()) {
            throw new IllegalArgumentException("x264Preset cannot be blank.");
        }
        this.x264Preset = x264Preset.trim();
        this.packagingProperties = packagingProperties;
    }

    public Duration resolveEffectiveEncodeTimeout(HlsLadderPlanner.HlsPackagingPlan plan) {
        Objects.requireNonNull(plan, "plan cannot be null.");
        if (packagingProperties != null) {
            return packagingProperties.resolveEncodeTimeout(plan.encodingProfile(), plan.videoTiers().size());
        }
        if (plan.encodingProfile() != HlsEncodingProfile.EFFICIENT_H264_V1) {
            return encodeTimeout;
        }
        int tiers = plan.videoTiers().size();
        Duration tierBudget = tiers <= 1
                ? HlsPackagingProperties.DEFAULT_EFFICIENT_ENCODE_TIMEOUT_1_TIER
                : (tiers == 2
                        ? HlsPackagingProperties.DEFAULT_EFFICIENT_ENCODE_TIMEOUT_2_TIER
                        : HlsPackagingProperties.DEFAULT_EFFICIENT_ENCODE_TIMEOUT_3_TIER);
        return encodeTimeout.compareTo(tierBudget) > 0 ? encodeTimeout : tierBudget;
    }

    public PackagingExecution packageToDirectory(
            Path sourceFile,
            Path outputRoot,
            HlsLadderPlanner.HlsPackagingPlan plan
    ) throws IOException, InterruptedException, TimeoutException {
        return packageToDirectory(sourceFile, outputRoot, plan, null, null);
    }

    public PackagingExecution packageToDirectory(
            Path sourceFile,
            Path outputRoot,
            HlsLadderPlanner.HlsPackagingPlan plan,
            Consumer<String> progressLineConsumer,
            BooleanSupplier cancelRequested
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(sourceFile, "sourceFile cannot be null.");
        Objects.requireNonNull(outputRoot, "outputRoot cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");

        if (!Files.isRegularFile(sourceFile)) {
            throw new IOException("Source MP4 does not exist: " + sourceFile);
        }

        Files.createDirectories(outputRoot);
        for (HlsLadderPlanner.VideoTierSpec tier : plan.videoTiers()) {
            Files.createDirectories(outputRoot.resolve(tier.relativeDir()));
        }
        if (plan.includeAudio()) {
            Files.createDirectories(outputRoot.resolve(plan.audioRelativeDir()));
        }

        boolean emitProgress = progressLineConsumer != null;
        Duration effectiveTimeout = resolveEffectiveEncodeTimeout(plan);
        List<String> command = buildFfmpegCommand(sourceFile.toAbsolutePath(), plan, emitProgress);
        BoundedSubprocessRunner.ProcessResult result = (emitProgress || cancelRequested != null)
                ? runner.executeStreaming(
                        command, outputRoot.toAbsolutePath(), effectiveTimeout, 64 * 1024, progressLineConsumer, cancelRequested)
                : runner.execute(command, outputRoot.toAbsolutePath(), effectiveTimeout, 64 * 1024);
        if (result.exitCode() != 0) {
            throw new IOException("FFmpeg HLS packaging failed (exit=" + result.exitCode() + "): " + result.output());
        }

        return new PackagingExecution(
                outputRoot.toAbsolutePath(),
                plan,
                command,
                result.elapsedMillis(),
                result.output()
        );
    }

    public AudioPackagingExecution packageAudioToDirectory(
            Path sourceFile,
            Path outputRoot,
            HlsLadderPlanner.AudioPackagingPlan plan
    ) throws IOException, InterruptedException, TimeoutException {
        return packageAudioToDirectory(sourceFile, outputRoot, plan, null, null);
    }

    public AudioPackagingExecution packageAudioToDirectory(
            Path sourceFile,
            Path outputRoot,
            HlsLadderPlanner.AudioPackagingPlan plan,
            Consumer<String> progressLineConsumer,
            BooleanSupplier cancelRequested
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(sourceFile, "sourceFile cannot be null.");
        Objects.requireNonNull(outputRoot, "outputRoot cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");

        if (!Files.isRegularFile(sourceFile)) {
            throw new IOException("Audio source file does not exist: " + sourceFile);
        }

        Files.createDirectories(outputRoot);
        boolean emitProgress = progressLineConsumer != null;
        List<String> command = buildAudioFfmpegCommand(sourceFile.toAbsolutePath(), plan, emitProgress);
        BoundedSubprocessRunner.ProcessResult result = (emitProgress || cancelRequested != null)
                ? runner.executeStreaming(
                        command, outputRoot.toAbsolutePath(), encodeTimeout, 64 * 1024, progressLineConsumer, cancelRequested)
                : runner.execute(command, outputRoot.toAbsolutePath(), encodeTimeout, 64 * 1024);
        if (result.exitCode() != 0) {
            throw new IOException("FFmpeg HLS audio packaging failed (exit=" + result.exitCode() + "): " + result.output());
        }

        return new AudioPackagingExecution(
                outputRoot.toAbsolutePath(),
                plan,
                command,
                result.elapsedMillis(),
                result.output()
        );
    }

    public List<String> buildAudioFfmpegCommand(
            Path absoluteSourceFile,
            HlsLadderPlanner.AudioPackagingPlan plan,
            boolean emitProgress
    ) {
        Objects.requireNonNull(absoluteSourceFile, "absoluteSourceFile cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegExecutable);
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-v");
        cmd.add("warning");
        cmd.add("-nostdin");
        if (emitProgress) {
            cmd.add("-progress");
            cmd.add("pipe:1");
            cmd.add("-nostats");
        }
        cmd.add("-threads");
        cmd.add(Integer.toString(ffmpegThreads));
        cmd.add("-i");
        cmd.add(absoluteSourceFile.toString());
        cmd.add("-vn");
        cmd.add("-sn");
        cmd.add("-dn");
        cmd.add("-map");
        cmd.add("0:a:" + plan.selectedAudioStreamIndex());
        cmd.add("-avoid_negative_ts");
        cmd.add("make_zero");
        cmd.add("-c:a:0");
        cmd.add("aac");
        cmd.add("-profile:a:0");
        cmd.add("aac_low");
        cmd.add("-threads:a:0");
        cmd.add(Integer.toString(ffmpegThreads));
        cmd.add("-b:a:0");
        cmd.add(plan.bitrateKbps() + "k");
        cmd.add("-ac");
        cmd.add(Integer.toString(plan.targetChannels()));
        cmd.add("-ar");
        cmd.add(Integer.toString(plan.targetSampleRateHz()));
        cmd.add("-f");
        cmd.add("hls");
        cmd.add("-hls_time");
        cmd.add(Integer.toString(plan.segmentDurationSeconds()));
        cmd.add("-hls_playlist_type");
        cmd.add("vod");
        cmd.add("-hls_segment_type");
        cmd.add("fmp4");
        cmd.add("-hls_flags");
        cmd.add("independent_segments+temp_file");
        cmd.add("-hls_fmp4_init_filename");
        cmd.add("init.mp4");
        cmd.add("-hls_segment_filename");
        cmd.add("seg_%05d.m4s");
        cmd.add("playlist.m3u8");
        return List.copyOf(cmd);
    }

    public List<String> buildFfmpegCommand(Path absoluteSourceFile, HlsLadderPlanner.HlsPackagingPlan plan) {
        return buildFfmpegCommand(absoluteSourceFile, plan, false);
    }

    public List<String> buildFfmpegCommand(
            Path absoluteSourceFile,
            HlsLadderPlanner.HlsPackagingPlan plan,
            boolean emitProgress
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegExecutable);
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-v");
        cmd.add("warning");
        cmd.add("-nostdin");
        if (emitProgress) {
            cmd.add("-progress");
            cmd.add("pipe:1");
            cmd.add("-nostats");
        }
        cmd.add("-threads");
        cmd.add(Integer.toString(ffmpegThreads));
        cmd.add("-i");
        cmd.add(absoluteSourceFile.toString());

        List<HlsLadderPlanner.VideoTierSpec> tiers = plan.videoTiers();
        StringBuilder filterGraph = new StringBuilder();
        if (tiers.size() > 1) {
            filterGraph.append("[0:v]split=").append(tiers.size());
            for (int i = 0; i < tiers.size(); i++) {
                filterGraph.append("[vin").append(i).append("]");
            }
            filterGraph.append(";");
        }
        for (int i = 0; i < tiers.size(); i++) {
            HlsLadderPlanner.VideoTierSpec tier = tiers.get(i);
            String inPad = tiers.size() > 1 ? "[vin" + i + "]" : "[0:v]";
            if (i > 0) {
                filterGraph.append(";");
            }
            filterGraph.append(inPad)
                    .append("scale=w=").append(tier.width())
                    .append(":h=").append(tier.height())
                    .append(":flags=bicubic,setsar=1[vout").append(i).append("]");
        }

        cmd.add("-filter_threads");
        cmd.add(Integer.toString(ffmpegThreads));
        cmd.add("-filter_complex_threads");
        cmd.add(Integer.toString(ffmpegThreads));
        cmd.add("-filter_complex");
        cmd.add(filterGraph.toString());

        for (int i = 0; i < tiers.size(); i++) {
            cmd.add("-map");
            cmd.add("[vout" + i + "]");
        }
        if (plan.includeAudio()) {
            cmd.add("-map");
            cmd.add("0:a:0");
        } else {
            cmd.add("-an");
            cmd.add("-sn");
            cmd.add("-dn");
        }
        cmd.add("-avoid_negative_ts");
        cmd.add("make_zero");

        String effectivePreset = plan.resolveEffectiveX264Preset(x264Preset);
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add(effectivePreset);
        cmd.add("-profile:v");
        cmd.add("high");
        cmd.add("-pix_fmt:v");
        cmd.add("yuv420p");
        cmd.add("-colorspace:v");
        cmd.add("bt709");
        cmd.add("-color_trc:v");
        cmd.add("bt709");
        cmd.add("-color_primaries:v");
        cmd.add("bt709");
        cmd.add("-sc_threshold:v");
        cmd.add("0");
        cmd.add("-force_key_frames:v");
        cmd.add("expr:gte(t,n_forced*" + plan.segmentDurationSeconds() + ")");

        int perStreamThreads = Math.max(1, Math.min(ffmpegThreads,
                (int) Math.ceil((double) ffmpegThreads / Math.max(1, tiers.size()))));
        int lookaheadThreads = (perStreamThreads <= 4) ? 1 : Math.min(2, perStreamThreads / 2);
        for (int i = 0; i < tiers.size(); i++) {
            HlsLadderPlanner.VideoTierSpec tier = tiers.get(i);
            cmd.add("-threads:v:" + i);
            cmd.add(Integer.toString(perStreamThreads));
            cmd.add("-crf:v:" + i);
            cmd.add(Integer.toString(tier.crf()));
            cmd.add("-maxrate:v:" + i);
            cmd.add(tier.maxrateKbps() + "k");
            cmd.add("-bufsize:v:" + i);
            cmd.add(tier.bufsizeKbps() + "k");
            if (tier.h264Level() != null && !tier.h264Level().isBlank()) {
                cmd.add("-level:v:" + i);
                cmd.add(tier.h264Level());
            }
            StringBuilder x264Params = new StringBuilder();
            if (tier.maxRefFrames() != null && tier.maxRefFrames() > 0) {
                x264Params.append("ref=").append(tier.maxRefFrames()).append(':');
            }
            x264Params.append("threads=").append(perStreamThreads)
                    .append(":lookahead_threads=").append(lookaheadThreads);
            cmd.add("-x264-params:v:" + i);
            cmd.add(x264Params.toString());
            cmd.add("-g:v:" + i);
            cmd.add(Integer.toString(plan.gopSizeFrames()));
            cmd.add("-keyint_min:v:" + i);
            cmd.add(Integer.toString(plan.gopSizeFrames()));
        }

        if (plan.includeAudio()) {
            cmd.add("-c:a:0");
            cmd.add("aac");
            cmd.add("-profile:a:0");
            cmd.add("aac_low");
            cmd.add("-b:a:0");
            cmd.add(plan.audioBitrateKbps() + "k");
            cmd.add("-ac");
            cmd.add(Integer.toString(plan.audioChannels()));
            cmd.add("-ar");
            cmd.add(Integer.toString(plan.audioSampleRateHz()));
        }

        StringBuilder streamMap = new StringBuilder();
        for (int i = 0; i < tiers.size(); i++) {
            if (i > 0) {
                streamMap.append(" ");
            }
            streamMap.append("v:").append(i);
            if (plan.includeAudio()) {
                streamMap.append(",agroup:").append(plan.audioGroupId());
            }
            streamMap.append(",name:").append(tiers.get(i).relativeDir());
        }
        if (plan.includeAudio()) {
            streamMap.append(" a:0,agroup:").append(plan.audioGroupId())
                    .append(",name:").append(plan.audioRelativeDir())
                    .append(",default:yes");
        }

        cmd.add("-f");
        cmd.add("hls");
        cmd.add("-hls_time");
        cmd.add(Integer.toString(plan.segmentDurationSeconds()));
        cmd.add("-hls_playlist_type");
        cmd.add("vod");
        cmd.add("-hls_segment_type");
        cmd.add("fmp4");
        cmd.add("-hls_flags");
        cmd.add("independent_segments+temp_file");
        cmd.add("-hls_fmp4_init_filename");
        cmd.add("init.mp4");
        cmd.add("-hls_segment_filename");
        cmd.add("%v/seg_%05d.m4s");
        cmd.add("-master_pl_name");
        cmd.add("master.m3u8");
        cmd.add("-var_stream_map");
        cmd.add(streamMap.toString());
        cmd.add("%v/playlist.m3u8");

        return List.copyOf(cmd);
    }
}
