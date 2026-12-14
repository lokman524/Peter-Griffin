package org.petergriffin.backend.dialogue;

/**
 * Failure of the dialogue stage: the LLM call or its response never produced a
 * usable list of lines. Kept distinct from {@code VoiceServiceException} so the
 * reel endpoint can tag the failing stage instead of returning an empty reel.
 */
public class DialogueServiceException extends RuntimeException {

    public DialogueServiceException(String message) {
        super(message);
    }

    public DialogueServiceException(String message, Throwable cause) {
        super(message, cause);
    }

    public String stage() {
        return "dialogue";
    }
}
