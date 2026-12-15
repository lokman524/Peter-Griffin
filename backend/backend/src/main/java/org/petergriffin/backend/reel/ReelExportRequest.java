package org.petergriffin.backend.reel;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Validated export request: the reel's sequence elements as received from the
 * browser plus the render options. {@code sequence} is forwarded verbatim to
 * the TTS renderer's {@code /render_reel} endpoint.
 */
public record ReelExportRequest(
        JsonNode sequence,
        String background,
        double speed,
        boolean preservePitch) {
}
