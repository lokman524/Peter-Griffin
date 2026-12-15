package org.petergriffin.backend.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.petergriffin.backend.sequence.WordSeqence;
import org.petergriffin.backend.sequence.WordSequenceElement;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Network-free tests for the Voice value object's JSON shape: the speaker
 * travels next to transcription, wordSeqence and audioData.
 */
class VoiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void jsonIncludesSpeakerNextToExistingFields(@TempDir Path storage) throws Exception {
        Path audio = storage.resolve("clip.wav");
        Files.write(audio, riffBytes());

        Voice peter = new Voice(audio, "Hey Stewie", wordSeqence());
        JsonNode peterJson = MAPPER.readTree(MAPPER.writeValueAsBytes(peter));
        assertEquals("PETER", peterJson.path("speaker").asText());
        assertEquals("Hey Stewie", peterJson.path("transcription").asText());
        assertTrue(peterJson.path("wordSeqence").has("wordSequenceElements"));
        assertTrue(peterJson.has("audioData"));

        Voice stewie = new Voice(audio, "What the deuce?", wordSeqence(), "stewie");
        JsonNode stewieJson = MAPPER.readTree(MAPPER.writeValueAsBytes(stewie));
        assertEquals("STEWIE", stewieJson.path("speaker").asText());

        Voice trimmed = new Voice(audio, "Freakin' sweet", wordSeqence(), " peter ");
        JsonNode trimmedJson = MAPPER.readTree(MAPPER.writeValueAsBytes(trimmed));
        assertEquals("PETER", trimmedJson.path("speaker").asText(),
                "speaker labels are trimmed and uppercased");
    }

    private static WordSeqence wordSeqence() {
        WordSeqence wordSeqence = new WordSeqence();
        wordSeqence.addToWordSequence(new WordSequenceElement("Line", 0f, 0.4f));
        return wordSeqence;
    }

    /** Smallest bytes that still look like a WAV file to a header check. */
    private static byte[] riffBytes() {
        byte[] bytes = new byte[44];
        bytes[0] = 'R';
        bytes[1] = 'I';
        bytes[2] = 'F';
        bytes[3] = 'F';
        bytes[8] = 'W';
        bytes[9] = 'A';
        bytes[10] = 'V';
        bytes[11] = 'E';
        return bytes;
    }
}
