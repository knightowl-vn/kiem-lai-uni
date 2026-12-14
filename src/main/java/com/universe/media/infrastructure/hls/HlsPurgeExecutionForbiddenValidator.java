package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Unconditional fail-closed startup guard ensuring remote HLS purge execution flags remain
 * disabled in MS-08 HLS-2B3C2A1 until an approved future C2B execution checkpoint explicitly
 * authorizes remote deletion.
 */
@Component
public class HlsPurgeExecutionForbiddenValidator {

    public HlsPurgeExecutionForbiddenValidator(
            @Value("${media.hls.purge.enabled:false}") boolean purgeEnabled,
            @Value("${media.hls.purge.execute-remote-delete:false}") boolean executeRemoteDelete
    ) {
        if (executeRemoteDelete) {
            throw new IllegalStateException(
                    "media.hls.purge.execute-remote-delete=true is forbidden in MS-08 HLS-2B3C2A1 "
                            + "(read-only planning only; C2B remote deletion has not been approved)."
            );
        }
        if (purgeEnabled) {
            throw new IllegalStateException(
                    "media.hls.purge.enabled=true is forbidden in MS-08 HLS-2B3C2A1; "
                            + "only read-only diagnostics via media.hls.purge.diagnostics.enabled=true are supported."
            );
        }
    }
}
