package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Isolated Spring lifecycle wiring for the dedicated HLS worker scheduler (MS-08 HLS-2B3C1).
 *
 * <p>Assembles ONLY when {@code media.hls.worker.schedule.enabled=true} together with all
 * B2 runtime prerequisites ({@link HlsPackagingWorkerScheduleCondition}). Does NOT activate
 * {@code @EnableScheduling} and never shares Spring's maintenance scheduler thread pool.
 */
@Configuration
@Conditional(HlsPackagingWorkerScheduleCondition.class)
public class HlsPackagingWorkerSchedulingConfiguration {

    private static final Logger log = LoggerFactory.getLogger(HlsPackagingWorkerSchedulingConfiguration.class);

    @Bean
    public HlsPackagingWorkerScheduler hlsPackagingWorkerScheduler(
            RunOneHlsPackagingJobUseCase runOneHlsPackagingJobUseCase,
            HlsWorkerSchedulingProperties schedulingProperties
    ) {
        return new HlsPackagingWorkerScheduler(
                runOneHlsPackagingJobUseCase,
                schedulingProperties.toPolicy()
        );
    }

    @Bean
    public SmartLifecycle hlsPackagingWorkerSchedulerLifecycle(HlsPackagingWorkerScheduler scheduler) {
        return new SmartLifecycle() {
            @Override
            public void start() {
                scheduler.start();
            }

            @Override
            public void stop() {
                HlsPackagingWorkerScheduler.SchedulerStopResult result = scheduler.stop();
                if (!result.safelyDrained()) {
                    log.warn("HLS worker scheduler stopped with incomplete physical drain: {}", result.diagnosticReason());
                }
            }

            @Override
            public void stop(Runnable callback) {
                try {
                    stop();
                } finally {
                    callback.run();
                }
            }

            @Override
            public boolean isRunning() {
                return scheduler.isRunning();
            }

            @Override
            public boolean isAutoStartup() {
                return true;
            }

            @Override
            public int getPhase() {
                // Stop scheduler cleanly before RunOneHlsPackagingJobUseCase destroyMethod and before datasource teardown
                return Integer.MAX_VALUE - 10;
            }
        };
    }
}
