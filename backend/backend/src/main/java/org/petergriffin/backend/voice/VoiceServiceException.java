package org.petergriffin.backend.voice;

/**
 * Failure of the voice stage: the TTS call, the audio artifact, or its lookup
 * under VOICE_STORAGE. The message names the file or the HTTP failure so a
 * caller can surface it instead of returning an empty reel.
 */
public class VoiceServiceException extends RuntimeException {

    public VoiceServiceException(String message) {
        super(message);
    }

    public VoiceServiceException(String message, Throwable cause) {
        super(message, cause);
    }

    public String stage() {
        return "voice";
    }
}
