package org.petergriffin.backend.reel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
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
    private static final ObjectMapper MAPPER = new ObjectMapper();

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
        synthesizeBatchInto(Map.of("Line one", "a.wav", "Line two", "b.wav"));

        Reel reel = reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(3, elements.size(), "two lines plus one pause");
        assertEquals("Line one", ((Voice) elements.get(0).getContent()).getTranscription());
        assertFalse(
                elements.get(1).getContent() instanceof Voice,
                "the pause must stay between the two lines");
        assertEquals("Line two", ((Voice) elements.get(2).getContent()).getTranscription());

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
        synthesizeBatchInto(Map.of("Line one", "a.wav", "Line two", "b.wav"));

        reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy."));
        assertTrue(storageFiles().isEmpty(), "storage must be empty after a successful reel, found " + storageFiles());

        doThrow(new VoiceServiceException(
                "voice TTS request to http://voice.test/synthesize failed: Read timed out"))
                .when(voiceService).synthesizeBatch(anyList());

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy.")));
        assertTrue(thrown.getMessage().contains("Read timed out"), "message was: " + thrown.getMessage());
        assertTrue(storageFiles().isEmpty(),
                "a failed batch must not leave audio behind, found " + storageFiles());
    }

    @Test
    void missingArtifactDeletesOtherBatchArtifacts() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one", "Line two"));
        doAnswer(invocation -> {
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            return List.of(
                    new VoiceClip("a.wav", wordSeqence()),
                    new VoiceClip("missing.wav", wordSeqence()));
        }).when(voiceService).synthesizeBatch(anyList());

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy.")));

        assertTrue(thrown.getMessage().contains("missing.wav"),
                "a missing artifact must name the file, message was: " + thrown.getMessage());
        assertTrue(storageFiles().isEmpty(),
                "the first line's audio must be deleted when the second line fails, found " + storageFiles());
    }

    @Test
    void missingArtifactFailsLoudly() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one"));
        doReturn(List.of(new VoiceClip("never-written.wav", wordSeqence())))
                .when(voiceService).synthesizeBatch(anyList());

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy.")));

        assertTrue(thrown.getMessage().contains("never-written.wav"),
                "a missing artifact must name the file, message was: " + thrown.getMessage());
    }

    @Test
    void streamEmitsDialoguesSegmentsAndDoneInSequenceOrder() throws Exception {
        doAnswer(invocation -> {
            List<String> lines = invocation.getArgument(0);
            VoiceService.ClipConsumer consumer = invocation.getArgument(1);
            assertEquals(List.of("Line one", "Line two"), lines, "blank and pause lines must not reach TTS");
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            Files.write(storage.resolve("b.wav"), RIFF_HEADER);
            consumer.accept(1, new VoiceClip("b.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), any());

        List<String> dialogues = List.of("Line one", "*TIME*", "", "Line two");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(dialogues, out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(5, events.size(), "dialogues + 3 segments + done");
        assertEquals("dialogues", events.get(0).path("type").asText());
        assertEquals("Line one", events.get(0).path("dialogues").get(0).asText());

        assertEquals("segment", events.get(1).path("type").asText());
        assertEquals(0, events.get(1).path("index").asInt());
        JsonNode first = events.get(1).path("element").path("content");
        assertEquals("Line one", first.path("transcription").asText());
        assertFalse(first.path("audioData").asText().isEmpty(), "audioData must be base64 serialized");
        assertFalse(first.path("wordSeqence").path("wordSequenceElements").isEmpty());

        assertEquals("segment", events.get(2).path("type").asText());
        assertEquals(1, events.get(2).path("index").asInt());
        assertEquals("pause", events.get(2).path("element").path("content").path("content").asText());

        assertEquals("segment", events.get(3).path("type").asText());
        assertEquals(2, events.get(3).path("index").asInt());
        assertEquals("Line two",
                events.get(3).path("element").path("content").path("transcription").asText());

        assertEquals("done", events.get(4).path("type").asText());
        assertTrue(storageFiles().isEmpty(), "streamed artifacts must be deleted, found " + storageFiles());
    }

    @Test
    void streamEmitsPausesBeforeAndAfterTheVoice() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(1);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(List.of("*TIME*", "Line one", "*TIME*"), out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(5, events.size());
        assertEquals(0, events.get(1).path("index").asInt());
        assertEquals("pause", events.get(1).path("element").path("content").path("content").asText());
        assertEquals(1, events.get(2).path("index").asInt());
        assertEquals("Line one",
                events.get(2).path("element").path("content").path("transcription").asText());
        assertEquals(2, events.get(3).path("index").asInt());
        assertEquals("pause", events.get(3).path("element").path("content").path("content").asText());
        assertEquals("done", events.get(4).path("type").asText());
        assertTrue(storageFiles().isEmpty());
    }

    @Test
    void streamEmitsVoiceErrorEventAndDeletesArtifacts() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(1);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            throw new VoiceServiceException(
                    "voice TTS stream from http://voice.test/synthesize_batch_stream failed at index 1: "
                            + "synthesis failed: boom");
        }).when(voiceService).synthesizeBatchStream(anyList(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(List.of("Line one", "Line two"), out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(3, events.size(), "dialogues + first segment + error (no done)");
        assertEquals("segment", events.get(1).path("type").asText());
        assertEquals("error", events.get(2).path("type").asText());
        assertEquals("voice", events.get(2).path("stage").asText());
        assertTrue(events.get(2).path("message").asText().contains("synthesis failed: boom"));
        assertTrue(storageFiles().isEmpty(), "partial artifacts must be deleted on voice failure");
    }

    @Test
    void streamCleansUpArtifactsWhenClientDisconnects() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(1);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), any());

        OutputStream disconnectAfterDialogues = new OutputStream() {
            private boolean wrote;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (wrote) {
                    throw new IOException("client disconnected");
                }
                wrote = true;
            }
        };

        IOException thrown = assertThrows(
                IOException.class,
                () -> reelService.streamReel(List.of("Line one"), disconnectAfterDialogues));
        assertTrue(thrown.getMessage().contains("client disconnected"));
        assertTrue(storageFiles().isEmpty(), "a disconnect must still delete streamed artifacts");
    }

    private List<JsonNode> parseEvents(byte[] body) throws IOException {
        List<JsonNode> events = new ArrayList<>();
        for (String line : new String(body, StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                events.add(MAPPER.readTree(line));
            }
        }
        return events;
    }

    private void synthesizeBatchInto(Map<String, String> lineToFilename) throws IOException {
        doAnswer(invocation -> {
            List<String> lines = invocation.getArgument(0);
            List<VoiceClip> clips = new ArrayList<>();
            for (String line : lines) {
                String filename = lineToFilename.get(line);
                if (filename == null) {
                    throw new AssertionError("unexpected batch line: " + line);
                }
                Files.write(storage.resolve(filename), RIFF_HEADER);
                clips.add(new VoiceClip(filename, wordSeqence()));
            }
            return clips;
        }).when(voiceService).synthesizeBatch(anyList());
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
