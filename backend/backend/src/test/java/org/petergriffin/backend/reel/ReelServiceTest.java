package org.petergriffin.backend.reel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.petergriffin.backend.dialogue.DialogueService;
import org.petergriffin.backend.prompt.Prompt;
import org.petergriffin.backend.sequence.SequenceElement;
import org.petergriffin.backend.sequence.WordSeqence;
import org.petergriffin.backend.sequence.WordSequenceElement;
import org.petergriffin.backend.voice.Voice;
import org.petergriffin.backend.voice.VoiceClip;
import org.petergriffin.backend.voice.VoiceService;
import org.petergriffin.backend.voice.VoiceServiceException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Network-free tests for the reel pipeline. The TTS call is stubbed; the audio
 * files deliberately live in a @TempDir that is not the working directory, so a
 * regression to `new File(filename)` style resolution cannot find them.
 */
class ReelServiceTest {

    private static final byte[] RIFF_HEADER = riffHeader();

    @TempDir
    Path storage;

    private DialogueService dialogueService;
    private VoiceService voiceService;
    private ReelService reelService;

    @BeforeEach
    void setUp() {
        dialogueService = mock(DialogueService.class);
        // A spy keeps the real resolve()/deleteArtifact() lifecycle while the
        // HTTP boundary stays stubbed.
        voiceService = spy(new VoiceService(mock(RestTemplate.class), "http://voice.test", storage.toString()));
        reelService = new ReelService(dialogueService, voiceService, storage.toString());
    }

    @Test
    void mixedDialogueAssemblesAudioAndPauses() throws Exception {
        assertNotEquals(
                Paths.get("").toAbsolutePath().normalize(),
                storage.toAbsolutePath().normalize(),
                "the storage directory must be different from the working directory");
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one", "*TIME*", "Line two"));
        synthesizeInto("Line one", "a.wav");
        synthesizeInto("Line two", "b.wav");

        Reel reel = reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(3, elements.size(), "two lines plus one pause");

        List<Voice> voices = new ArrayList<>();
        int pauses = 0;
        for (SequenceElement element : elements) {
            Object content = element.getContent();
            if (content instanceof Voice) {
                voices.add((Voice) content);
            } else {
                pauses++;
            }
        }

        assertEquals(2, voices.size(), "both audio files must be resolved from VOICE_STORAGE, not the CWD");
        assertEquals(1, pauses);
        for (Voice voice : voices) {
            List<WordSequenceElement> words = voice.getWordSeqence().getWordSequenceElements();
            assertFalse(words.isEmpty(), "voice element " + voice.getTranscription() + " has no word timings");
            for (WordSequenceElement word : words) {
                assertTrue(word.getStart() < word.getEnd(), "word " + word.getWord() + " has invalid timings");
            }
            assertTrue(voice.getAudioData().length > 0);
        }
    }

    @Test
    void artifactsAreDeletedOnSuccessAndOnFailure() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one", "Line two"));
        synthesizeInto("Line one", "a.wav");
        synthesizeInto("Line two", "b.wav");

        reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy."));
        assertTrue(storageFiles().isEmpty(), "storage must be empty after a successful reel, found " + storageFiles());

        doThrow(new VoiceServiceException(
                "voice TTS request to http://voice.test/synthesize failed: Read timed out"))
                .when(voiceService).synthesize("Line two");

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy.")));
        assertTrue(thrown.getMessage().contains("Read timed out"), "message was: " + thrown.getMessage());
        assertTrue(storageFiles().isEmpty(),
                "the first line's audio must be deleted when the second line fails, found " + storageFiles());
    }

    @Test
    void missingArtifactFailsLoudly() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one"));
        doReturn(new VoiceClip("never-written.wav", wordSeqence()))
                .when(voiceService).synthesize("Line one");

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy.")));

        assertTrue(thrown.getMessage().contains("never-written.wav"),
                "a missing artifact must name the file, message was: " + thrown.getMessage());
    }

    private void synthesizeInto(String line, String filename) throws IOException {
        doAnswer(invocation -> {
            Files.write(storage.resolve(filename), RIFF_HEADER);
            return new VoiceClip(filename, wordSeqence());
        }).when(voiceService).synthesize(line);
    }

    private List<Path> storageFiles() throws IOException {
        try (Stream<Path> files = Files.list(storage)) {
            return files.toList();
        }
    }

    private static WordSeqence wordSeqence() {
        WordSeqence wordSeqence = new WordSeqence();
        wordSeqence.addToWordSequence(new WordSequenceElement("Line", 0f, 0.4f));
        wordSeqence.addToWordSequence(new WordSequenceElement("one", 0.4f, 0.9f));
        return wordSeqence;
    }

    /** Smallest bytes that still look like a WAV file to a header check. */
    private static byte[] riffHeader() {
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
