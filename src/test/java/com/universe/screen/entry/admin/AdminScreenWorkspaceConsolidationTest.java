package com.universe.screen.entry.admin;

import com.universe.media.application.hls.MediaWorkerHealthContractService;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.PackagingJobStatusCounts;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.screen.infrastructure.media.ScreenWorkerHealthAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ui.ConcurrentModel;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS08-MEDIA-UX-CONSOLIDATE01: Empty-worker duplicate read correction and overview semantics")
class AdminScreenWorkspaceConsolidationTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    @Test
    @DisplayName("Empty worker table: JSON /api/status performs exactly 1 status-count read and 1 worker-list read (no duplicate fallback read) and preserves exact no-worker semantics")
    void emptyWorkerTablePerformsSinglePassForJsonEndpoint() {
        MediaWorkerNodeRepositoryPort nodeRepo = mock(MediaWorkerNodeRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        ClockPort clock = () -> NOW;

        when(jobRepo.summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any()))
                .thenReturn(new PackagingJobStatusCounts(4L, 0L, 1L, 2L, 0L));
        when(nodeRepo.findAllOrderedByHeartbeatDesc()).thenReturn(List.of());

        MediaWorkerHealthContractService service = new MediaWorkerHealthContractService(
                nodeRepo, jobRepo, clock,
                Duration.ofSeconds(90), Duration.ofSeconds(180),
                536_870_912L, 536_870_912L
        );
        ScreenWorkerHealthAdapter adapter = new ScreenWorkerHealthAdapter(service);
        AdminScreenWorkerHealthController controller = new AdminScreenWorkerHealthController(adapter);

        var response = controller.getWorkerHealthStatus(null);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().workers()).isEmpty();
        assertThat(response.getBody().primary()).isNotNull();
        assertThat(response.getBody().primary().workerId()).isNull();
        assertThat(response.getBody().primary().displayName()).isEqualTo("Chưa có máy xử lý đăng ký");
        assertThat(response.getBody().primary().observedState()).isEqualTo("OFFLINE");
        assertThat(response.getBody().primary().runtimeRole()).isEqualTo("UNKNOWN");
        assertThat(response.getBody().primary().pendingPackagingJobs()).isEqualTo(4L);
        assertThat(response.getBody().primary().r2HealthState()).isEqualTo("UNKNOWN");
        assertThat(response.getBody().primary().actionableNotice())
                .contains("Chưa ghi nhận tín hiệu từ máy xử lý media");

        // Exact bounded repository call verification: 2 reads total (eliminated 5 -> 2 duplicate fallback reads)
        verify(jobRepo, times(1)).summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any());
        verify(nodeRepo, times(1)).findAllOrderedByHeartbeatDesc();
        verifyNoMoreInteractions(jobRepo, nodeRepo);
    }

    @Test
    @DisplayName("Empty worker table: SSR workerHealthPage sets activeMenu='screen' and performs exactly 2 repository reads")
    void emptyWorkerTablePerformsSinglePassForSsrPage() {
        MediaWorkerNodeRepositoryPort nodeRepo = mock(MediaWorkerNodeRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        ClockPort clock = () -> NOW;

        when(jobRepo.summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any()))
                .thenReturn(new PackagingJobStatusCounts(0L, 0L, 0L, 0L, 0L));
        when(nodeRepo.findAllOrderedByHeartbeatDesc()).thenReturn(List.of());

        MediaWorkerHealthContractService service = new MediaWorkerHealthContractService(
                nodeRepo, jobRepo, clock,
                Duration.ofSeconds(90), Duration.ofSeconds(180),
                536_870_912L, 536_870_912L
        );
        AdminScreenWorkerHealthController controller = new AdminScreenWorkerHealthController(
                new ScreenWorkerHealthAdapter(service)
        );
        ConcurrentModel model = new ConcurrentModel();

        String viewName = controller.workerHealthPage(model, null);
        assertThat(viewName).isEqualTo("admin/screen/worker-health");
        assertThat(model.getAttribute("activeMenu")).isEqualTo("screen");
        assertThat(model.getAttribute("activeWorkspaceTab")).isEqualTo("queue");
        assertThat(model.getAttribute("primaryWorker")).isNotNull();

        verify(jobRepo, times(1)).summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any());
        verify(nodeRepo, times(1)).findAllOrderedByHeartbeatDesc();
        verifyNoMoreInteractions(jobRepo, nodeRepo);
    }

    @Test
    @DisplayName("Populated worker table: JSON /api/status performs exactly 2 repository reads and returns live worker")
    void populatedWorkerTablePerformsSinglePass() {
        MediaWorkerNodeRepositoryPort nodeRepo = mock(MediaWorkerNodeRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        ClockPort clock = () -> NOW;

        MediaWorkerNode kaliNode = new MediaWorkerNode(
                "worker-kali-01", "Kali Media Worker", "MEDIA_WORKER",
                "ms08-next05-06", 1, "worker-kali-01-sources",
                true, 1, 0, 1, 1,
                120_000_000_000L, 500_000_000_000L,
                50_000_000_000L, 100_000_000_000L,
                1_073_741_824L, 1,
                "HEALTHY", null, NOW.minusSeconds(10),
                "HEALTHY", true, true,
                null,
                NOW.minusSeconds(15), NOW.minusSeconds(3600), NOW.minusSeconds(15)
        );
        when(jobRepo.summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any()))
                .thenReturn(new PackagingJobStatusCounts(2L, 1L, 0L, 5L, 0L));
        when(nodeRepo.findAllOrderedByHeartbeatDesc()).thenReturn(List.of(kaliNode));

        MediaWorkerHealthContractService service = new MediaWorkerHealthContractService(
                nodeRepo, jobRepo, clock,
                Duration.ofSeconds(90), Duration.ofSeconds(180),
                536_870_912L, 536_870_912L
        );
        AdminScreenWorkerHealthController controller = new AdminScreenWorkerHealthController(
                new ScreenWorkerHealthAdapter(service)
        );

        var response = controller.getWorkerHealthStatus(null);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().workers()).hasSize(1);
        assertThat(response.getBody().primary().workerId()).isEqualTo("worker-kali-01");
        assertThat(response.getBody().primary().observedState()).isEqualTo("ONLINE_BUSY");
        assertThat(response.getBody().primary().pendingPackagingJobs()).isEqualTo(2L);

        verify(jobRepo, times(1)).summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any());
        verify(nodeRepo, times(1)).findAllOrderedByHeartbeatDesc();
        verifyNoMoreInteractions(jobRepo, nodeRepo);
    }

    @Test
    @DisplayName("Empty worker table: direct getPrimaryWorkerHealthSnapshot() also executes exactly 2 repository reads (down from 3)")
    void directPrimaryWorkerSnapshotOnEmptyTableExecutesSinglePass() {
        MediaWorkerNodeRepositoryPort nodeRepo = mock(MediaWorkerNodeRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        ClockPort clock = () -> NOW;

        when(jobRepo.summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any()))
                .thenReturn(new PackagingJobStatusCounts(1L, 0L, 0L, 0L, 0L));
        when(nodeRepo.findAllOrderedByHeartbeatDesc()).thenReturn(List.of());

        MediaWorkerHealthContractService service = new MediaWorkerHealthContractService(
                nodeRepo, jobRepo, clock,
                Duration.ofSeconds(90), Duration.ofSeconds(180),
                536_870_912L, 536_870_912L
        );

        var primary = service.getPrimaryWorkerHealthSnapshot();
        assertThat(primary.workerId()).isNull();
        assertThat(primary.pendingPackagingJobs()).isEqualTo(1L);

        verify(jobRepo, times(1)).summarizeStatusCounts(eq(MediaVideoPackagingMode.HYBRID), any());
        verify(nodeRepo, times(1)).findAllOrderedByHeartbeatDesc();
        verifyNoMoreInteractions(jobRepo, nodeRepo);
    }
}
