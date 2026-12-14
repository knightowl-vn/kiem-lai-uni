package com.universe.media.application.hls;

/**
 * In-process bounded admission boundary checked before claiming an HLS packaging job (MS-08 HLS-2B3B2).
 *
 * <p>Permits represent local compute and storage capacity (not distributed DB locks) and MUST remain
 * held until any spawned physical work has actually terminated.
 */
public interface HlsWorkerAdmissionPort {

    /**
     * Exact-once idempotent admission lease held for the duration of a physical attempt.
     */
    interface AdmissionLease {
        void release();

        boolean isReleased();
    }

    /**
     * Structured outcome of an admission attempt.
     */
    record AdmissionDecision(
            boolean admitted,
            AdmissionLease lease,
            String reasonCode,
            String detailMessage
    ) {
        public static AdmissionDecision admitted(AdmissionLease lease) {
            if (lease == null) {
                throw new IllegalArgumentException("Admitted AdmissionDecision requires non-null AdmissionLease.");
            }
            return new AdmissionDecision(true, lease, null, null);
        }

        public static AdmissionDecision rejected(String reasonCode, String detailMessage) {
            if (reasonCode == null || reasonCode.isBlank()) {
                throw new IllegalArgumentException("reasonCode cannot be blank.");
            }
            return new AdmissionDecision(false, null, reasonCode, detailMessage);
        }
    }

    AdmissionDecision tryAcquire();

    int availablePermits();

    int maxConcurrentPermits();
}
