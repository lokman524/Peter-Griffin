package org.petergriffin.backend.prompt;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/***
 * Class for storing prompt contents including the user content and the system message
 */
public class Prompt {

    /** Appended to the user's content before it reaches the dialogue service. */
    private static final String CONTENT_WRAPPER =
            "\n\nTurn the notes above into a short, natural Family Guy-style conversation about the topic. " +
            "The conversation is strictly between Peter Griffin and Stewie Griffin: Peter must be one of the speakers " +
            "and the other speaker must be Stewie (do not include any other characters). " +
            "Write each line as 'SPEAKER: dialogue text' where SPEAKER is exactly PETER or STEWIE in uppercase. " +
            "Output only the dialogue lines separated by '/'. " +
            "Pauses are rare: a pause line '*TIME TO THINK*' is allowed ONLY immediately after a line that directly asks " +
            "the audience a question (for example 'What do you think?' or 'Can you guess?'); any line containing '*' becomes a pause. " +
            "Such audience questions must end with a question mark '?'. " +
            "Allow at most one pause line '*TIME TO THINK*' immediately after such a question, and never place a pause " +
            "after statements, greetings, answers, or ordinary character-to-character back-and-forth. " +
            "If the conversation never directly asks the audience a question, include no pause lines. " +
            "Keep lines concise so they are easy to voice, and add natural Family Guy flavour or catchphrases where appropriate " +
            "(for example 'Hey Stewie', 'What the deuce?', 'Freakin' sweet') without overdoing it. " +
            "The voiced conversation must last at least 60 seconds: write at least 16 concise dialogue lines " +
            "(roughly 180+ words total) without filler repetition. " +
            "Below are some ground rules to be followed: " +
            "Do NOT use action words like *throws up* or *pulls out a gun*. " +
            "Do not use excessive punctuation.";

    /** Sentence used when a caller does not supply prompt settings. */
    private static final String DEFAULT_SETTINGS =
            "You are a helpful assistant that writes short, natural Family Guy-style conversations for short form videos.";

    private String promptContent;
    private String promptSettings;

    public Prompt (String promptContent){
        this(promptContent, null);
    }

    private Prompt(String promptContent, String promptSettings) {
        this.promptContent = promptContent + CONTENT_WRAPPER;
        this.promptSettings = promptSettings == null || promptSettings.isBlank()
                ? DEFAULT_SETTINGS
                : promptSettings;
    }

    /**
     * Explicit JSON binding. The single-argument constructor is ambiguous to
     * Jackson (delegating creator or property creator), so the request body is
     * read here instead: promptSettings is optional, promptContent is required
     * by the frontend contract but not validated here.
     */
    @JsonCreator
    static Prompt fromJson(
            @JsonProperty("promptContent") String promptContent,
            @JsonProperty("promptSettings") String promptSettings) {
        return new Prompt(promptContent, promptSettings);
    }

    //GETTERS and SETTERS

    public String getPromptContent() {
        return promptContent;
    }

    public void setPromptContent(String promptContent) {
        this.promptContent = promptContent;
    }

    public String getPromptSettings() {
        return promptSettings;
    }

    public void setPromptSettings(String promptSettings) {
        this.promptSettings = promptSettings;
    }

}
