package org.petergriffin.backend.prompt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the dialogue prompt contract: strictly Peter and Stewie, uppercase
 * speaker labels, 60s floor, audience-question pauses and no Lois catchphrase.
 */
class PromptTest {

    @Test
    void wrapperRestrictsConversationToPeterAndStewie() {
        String content = new Prompt("Explain photosynthesis.").getPromptContent();

        assertTrue(content.contains("Explain photosynthesis."), "user notes must be kept");
        assertTrue(content.contains("strictly between Peter Griffin and Stewie Griffin"),
                "the conversation must be Peter and Stewie only");
        assertTrue(content.contains("Peter must be one of the speakers"),
                "Peter must remain mandatory");
        assertTrue(content.contains("PETER or STEWIE"), "speaker labels must be PETER or STEWIE only");
        assertFalse(content.contains("LOIS") || content.contains("Lois") || content.contains("Lois!"),
                "Lois must be gone from the prompt contract");
        assertFalse(content.toLowerCase().contains("either stewie"),
                "the old either/whichever speaker choice must be gone");
        assertTrue(content.contains("60 seconds"), "the 60 second guidance must remain");
        assertTrue(content.contains("audience a question"), "audience-question-only pauses must remain");
        assertTrue(content.contains("Hey Stewie") && content.contains("What the deuce?")
                        && content.contains("Freakin' sweet"),
                "Peter/Stewie catchphrases must remain");
        assertTrue(content.contains("Do NOT use action words"), "action word ban must remain");
        assertTrue(content.contains("Do not use excessive punctuation"), "punctuation rule must remain");
    }

    @Test
    void blankSettingsFallBackToDefault() {
        Prompt prompt = Prompt.fromJson("Notes", "   ");
        assertTrue(prompt.getPromptSettings().contains("Family Guy-style conversations"));
        assertEquals("Notes", prompt.getPromptContent().substring(0, 5));
    }
}
