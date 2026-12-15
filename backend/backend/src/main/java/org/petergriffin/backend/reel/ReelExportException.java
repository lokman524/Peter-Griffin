package org.petergriffin.backend.reel;

import org.springframework.http.HttpStatus;

/**
 * Failure of the export stage: the request to the TTS renderer failed, timed
 * out, or returned something other than a non-empty {@code video/mp4} body.
 * Stage-tagged so the controller can answer {"stage":"export"} with the mapped
 * status (400/413 for renderer input errors, 502 otherwise).
 */
public class ReelExportException extends RuntimeException {

    private final HttpStatus status;

    public ReelExportException(String message) {
        this(message, HttpStatus.BAD_GATEWAY, null);
    }

    public ReelExportException(String message, Throwable cause) {
        this(message, HttpStatus.BAD_GATEWAY, cause);
    }

    public ReelExportException(String message, HttpStatus status) {
        this(message, status, null);
    }

    public ReelExportException(String message, HttpStatus status, Throwable cause) {
        super(message, cause);
        this.status = status == null ? HttpStatus.BAD_GATEWAY : status;
    }

    public String stage() {
        return "export";
    }

    public HttpStatus status() {
        return status;
    }
}
