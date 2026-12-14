package org.petergriffin.backend.prompt;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/***
 * Class for storing prompt contents including the user content and the system message
 */
public class Prompt {

    /** Appended to the user's content before it reaches the dialogue service. */
    private static final String CONTENT_WRAPPER =
            "The Above is the content of a notebook from a coursework provided by a fellow student. Please act as a cool teacher and give me a series of dialogues to test the knowledge of the student of the note. The dialogue structure will be as follow: 'Welcome to the [Quiz title (e.g AP Economics)] Quiz.' / 'This quiz is to [target of the quiz]' / 'Question one, [Insert Question Here] / *TIME TO THINK*  / 'The answer is [Answer to the question], [short elaboration of the answer] ... The dialogues should be outputed in a text seperated by /. Above there should be sections of [*TIME TO THINK*] to indicate when should the student start thinking the question There should be 5 questions in total, Below is some ground rules to be followed:" +
            "Do NOT use action words like *throws up* or *pulls out a gun*" +
            "Do not use excessive punctuation";

    /** Sentence used when a caller does not supply prompt settings. */
    private static final String DEFAULT_SETTINGS = "You are a assistance in generating short form videos";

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
