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
import org.petergriffin.backend.voice.Pause;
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
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one?", "*TIME*", "Line two"));
        synthesizeBatchInto(Map.of("Line one?", "a.wav", "Line two", "b.wav"));

        Reel reel = reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(4, elements.size(), "two lines, inline pause, and trailing floor pause");
        assertEquals("Line one?", ((Voice) elements.get(0).getContent()).getTranscription());
        assertFalse(
                elements.get(1).getContent() instanceof Voice,
                "the pause must stay between the two lines");
        assertEquals("Line two", ((Voice) elements.get(2).getContent()).getTranscription());
        assertFalse(
                elements.get(3).getContent() instanceof Voice,
                "a short reel must end with a filler pause");
        assertEquals(53.2f, ((Pause) elements.get(3).getContent()).getDuration(), 0.01f,
                "filler pause must cover the exact shortfall to 60s");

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
        assertEquals(2, pauses, "one inline pause plus the trailing floor pause");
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
    void speakerPrefixesAreStrippedForTtsAndPreservedOnVoices() throws Exception {
        List<String> dialogues = List.of(
                "PETER: Hey Stewie",
                "stewie: What the deuce?",
                "LOIS: Peter!",
                "No prefix line?",
                "*TIME TO THINK*",
                "",
                "PETER:");
        when(dialogueService.GenerateDialogues(any())).thenReturn(dialogues);
        synthesizeBatchInto(Map.of(
                "Hey Stewie", "a.wav",
                "What the deuce?", "b.wav",
                "LOIS: Peter!", "c.wav",
                "No prefix line?", "d.wav"));

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        org.mockito.ArgumentCaptor<List<String>> ttsLines = org.mockito.ArgumentCaptor.forClass(List.class);
        org.mockito.ArgumentCaptor<List<String>> ttsSpeakers = org.mockito.ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(voiceService).synthesizeBatch(ttsLines.capture(), ttsSpeakers.capture());
        assertEquals(
                List.of("Hey Stewie", "What the deuce?", "LOIS: Peter!", "No prefix line?"),
                ttsLines.getValue(),
                "known speaker labels are stripped before reaching TTS; unknown labels keep the text intact");
        assertEquals(
                List.of("PETER", "STEWIE", "PETER", "PETER"),
                ttsSpeakers.getValue(),
                "speakers must be aligned 1:1 with lines; unknown or missing labels fall back to PETER");

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(6, elements.size(), "four speaker lines, the inline pause, and the trailing floor pause");

        Voice peter = (Voice) elements.get(0).getContent();
        assertEquals("PETER", peter.getSpeaker());
        assertEquals("Hey Stewie", peter.getTranscription());

        Voice stewie = (Voice) elements.get(1).getContent();
        assertEquals("STEWIE", stewie.getSpeaker());
        assertEquals("What the deuce?", stewie.getTranscription());

        Voice lois = (Voice) elements.get(2).getContent();
        assertEquals("PETER", lois.getSpeaker(), "an unsupported label such as LOIS falls back to PETER");
        assertEquals("LOIS: Peter!", lois.getTranscription(),
                "an unsupported label must leave the line text intact");

        Voice unnamed = (Voice) elements.get(3).getContent();
        assertEquals("PETER", unnamed.getSpeaker(), "a line with no prefix defaults to PETER");
        assertEquals("No prefix line?", unnamed.getTranscription());

        assertFalse(elements.get(4).getContent() instanceof Voice, "the pause must stay in place");
        assertFalse(elements.get(5).getContent() instanceof Voice, "a short reel ends with a filler pause");
        assertEquals(51.4f, ((Pause) elements.get(5).getContent()).getDuration(), 0.01f);
        assertEquals(dialogues, reel.getDialogues(), "Reel.dialogues stays the raw dialogue lines");
        assertTrue(storageFiles().isEmpty(), "speaker lines must still clean up their artifacts");
    }

    @Test
    void fullNameSpeakerAliasesAreStrippedAndMapped() throws Exception {
        List<String> dialogues = List.of(
                "PETER GRIFFIN: Hey Stewie",
                "stewie griffin: What the deuce?",
                "Lois Griffin: Peter!",
                "Unknown Narrator: Once upon a time");
        when(dialogueService.GenerateDialogues(any())).thenReturn(dialogues);
        synthesizeBatchInto(Map.of(
                "Hey Stewie", "a.wav",
                "What the deuce?", "b.wav",
                "Lois Griffin: Peter!", "c.wav",
                "Unknown Narrator: Once upon a time", "d.wav"));

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        org.mockito.ArgumentCaptor<List<String>> ttsLines = org.mockito.ArgumentCaptor.forClass(List.class);
        org.mockito.ArgumentCaptor<List<String>> ttsSpeakers = org.mockito.ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(voiceService).synthesizeBatch(ttsLines.capture(), ttsSpeakers.capture());
        assertEquals(
                List.of("Hey Stewie", "What the deuce?", "Lois Griffin: Peter!",
                        "Unknown Narrator: Once upon a time"),
                ttsLines.getValue(),
                "full-name speaker aliases must be stripped before reaching TTS; unsupported ones stay intact");
        assertEquals(
                List.of("PETER", "STEWIE", "PETER", "PETER"),
                ttsSpeakers.getValue(),
                "removed character aliases and unknown labels fall back to PETER");

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals("PETER", ((Voice) elements.get(0).getContent()).getSpeaker());
        assertEquals("Hey Stewie", ((Voice) elements.get(0).getContent()).getTranscription());
        assertEquals("STEWIE", ((Voice) elements.get(1).getContent()).getSpeaker());
        assertEquals("What the deuce?", ((Voice) elements.get(1).getContent()).getTranscription());
        assertEquals("PETER", ((Voice) elements.get(2).getContent()).getSpeaker(),
                "Lois is no longer a recognised speaker");
        assertEquals("Lois Griffin: Peter!", ((Voice) elements.get(2).getContent()).getTranscription(),
                "an unsupported full-name alias must leave the line text intact");
        Voice unknown = (Voice) elements.get(3).getContent();
        assertEquals("PETER", unknown.getSpeaker(), "an unknown label defaults to PETER");
        assertEquals("Unknown Narrator: Once upon a time", unknown.getTranscription(),
                "an unknown label must leave the line text intact");
        assertTrue(storageFiles().isEmpty(), "alias lines must still clean up their artifacts");
    }

    @Test
    void trailingPauseCeilRoundingKeepsSixtySecondFloor() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one"));
        doAnswer(invocation -> {
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            // 59.986s + 0.01s would be 59.996s under nearest rounding; ceiling
            // rounding must pad past the 60s floor instead.
            return List.of(new VoiceClip("a.wav", wordSeqence(), 59.986f));
        }).when(voiceService).synthesizeBatch(anyList(), anyList());

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(2, elements.size(), "one voice plus the trailing floor pause");
        Pause filler = (Pause) elements.get(1).getContent();
        double total = 59.986 + filler.getDuration();
        assertTrue(filler.getDuration() >= 0.01f, "a non-trivial shortfall must be padded");
        assertTrue(total >= 60.0,
                "the padded reel timeline must be at least 60s, was " + total);
    }

    @Test
    void artifactsAreDeletedOnSuccessAndOnFailure() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one", "Line two"));
        synthesizeBatchInto(Map.of("Line one", "a.wav", "Line two", "b.wav"));

        reelService.createReel(new Prompt("Photosynthesis converts light into chemical energy."));
        assertTrue(storageFiles().isEmpty(), "storage must be empty after a successful reel, found " + storageFiles());

        doThrow(new VoiceServiceException(
                "voice TTS request to http://voice.test/synthesize failed: Read timed out"))
                .when(voiceService).synthesizeBatch(anyList(), anyList());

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
        }).when(voiceService).synthesizeBatch(anyList(), anyList());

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
                .when(voiceService).synthesizeBatch(anyList(), anyList());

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
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            assertEquals(List.of("Line one?", "Line two"), lines, "blank and pause lines must not reach TTS");
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            Files.write(storage.resolve("b.wav"), RIFF_HEADER);
            consumer.accept(1, new VoiceClip("b.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

        List<String> dialogues = List.of("Line one?", "*TIME*", "", "Line two");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(dialogues, out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(6, events.size(), "dialogues + 3 segments + trailing floor pause + done");
        assertEquals("dialogues", events.get(0).path("type").asText());
        assertEquals("Line one?", events.get(0).path("dialogues").get(0).asText());

        assertEquals("segment", events.get(1).path("type").asText());
        assertEquals(0, events.get(1).path("index").asInt());
        JsonNode first = events.get(1).path("element").path("content");
        assertEquals("Line one?", first.path("transcription").asText());
        assertFalse(first.path("audioData").asText().isEmpty(), "audioData must be base64 serialized");
        assertFalse(first.path("wordSeqence").path("wordSequenceElements").isEmpty());

        assertEquals("segment", events.get(2).path("type").asText());
        assertEquals(1, events.get(2).path("index").asInt());
        assertEquals("pause", events.get(2).path("element").path("content").path("content").asText());

        assertEquals("segment", events.get(3).path("type").asText());
        assertEquals(2, events.get(3).path("index").asInt());
        assertEquals("Line two",
                events.get(3).path("element").path("content").path("transcription").asText());

        assertEquals("segment", events.get(4).path("type").asText());
        assertEquals(3, events.get(4).path("index").asInt(), "trailing pause keeps indices contiguous");
        JsonNode floorPause = events.get(4).path("element").path("content");
        assertEquals("pause", floorPause.path("content").asText());
        assertEquals(53.2f, (float) floorPause.path("duration").asDouble(), 0.01f);

        assertEquals("done", events.get(5).path("type").asText());
        assertTrue(storageFiles().isEmpty(), "streamed artifacts must be deleted, found " + storageFiles());
    }

    @Test
    void streamEmitsSpeakerMetadataAndStripsPrefixesBeforeTts() throws Exception {
        doAnswer(invocation -> {
            List<String> lines = invocation.getArgument(0);
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            assertEquals(
                    List.of("Hey Stewie?", "lois: Hi Peter", "What the deuce?"),
                    lines,
                    "known speaker prefixes must be stripped before TTS, blanks skipped");
            List<String> speakers = invocation.getArgument(1);
            assertEquals(
                    List.of("PETER", "PETER", "STEWIE"),
                    speakers,
                    "speakers must be aligned with the streamed lines; Lois is unknown and defaults to PETER");
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            Files.write(storage.resolve("b.wav"), RIFF_HEADER);
            consumer.accept(1, new VoiceClip("b.wav", wordSeqence()));
            Files.write(storage.resolve("c.wav"), RIFF_HEADER);
            consumer.accept(2, new VoiceClip("c.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

        List<String> dialogues = List.of(
                "PETER: Hey Stewie?",
                "*TIME TO THINK*",
                "",
                "lois: Hi Peter",
                "STEWIE: What the deuce?");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(dialogues, out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(7, events.size(), "dialogues + 4 segments + trailing floor pause + done");
        assertEquals("PETER: Hey Stewie?", events.get(0).path("dialogues").get(0).asText(),
                "dialogues event keeps the raw lines");

        JsonNode first = events.get(1).path("element").path("content");
        assertEquals(0, events.get(1).path("index").asInt());
        assertEquals("PETER", first.path("speaker").asText());
        assertEquals("Hey Stewie?", first.path("transcription").asText());

        assertEquals(1, events.get(2).path("index").asInt());
        assertEquals("pause", events.get(2).path("element").path("content").path("content").asText());

        JsonNode lois = events.get(3).path("element").path("content");
        assertEquals(2, events.get(3).path("index").asInt(), "the blank line must not shift indices");
        assertEquals("PETER", lois.path("speaker").asText(),
                "the unsupported Lois label falls back to PETER");
        assertEquals("lois: Hi Peter", lois.path("transcription").asText(),
                "the unsupported label stays in the spoken text");

        JsonNode stewie = events.get(4).path("element").path("content");
        assertEquals(3, events.get(4).path("index").asInt());
        assertEquals("STEWIE", stewie.path("speaker").asText());
        assertEquals("What the deuce?", stewie.path("transcription").asText());

        assertEquals(4, events.get(5).path("index").asInt());
        assertEquals("pause", events.get(5).path("element").path("content").path("content").asText());
        assertEquals(52.3f,
                (float) events.get(5).path("element").path("content").path("duration").asDouble(), 0.01f);

        assertEquals("done", events.get(6).path("type").asText());
        assertTrue(storageFiles().isEmpty(), "streamed speaker artifacts must be deleted");
    }

    @Test
    void streamKeepsOnlyQuestionPausesAndDropsLeadingPause() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            Files.write(storage.resolve("b.wav"), RIFF_HEADER);
            consumer.accept(1, new VoiceClip("b.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(List.of("*TIME*", "Line one?", "*TIME*", "Line two"), out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(6, events.size(), "dialogues + voice, pause, voice, filler + done");
        assertEquals(0, events.get(1).path("index").asInt());
        assertEquals("Line one?",
                events.get(1).path("element").path("content").path("transcription").asText(),
                "a leading pause has no preceding question and must be dropped");
        assertEquals(1, events.get(2).path("index").asInt());
        assertEquals("pause", events.get(2).path("element").path("content").path("content").asText());
        assertEquals(5f,
                (float) events.get(2).path("element").path("content").path("duration").asDouble(), 0.01f);
        assertEquals(2, events.get(3).path("index").asInt());
        assertEquals("Line two",
                events.get(3).path("element").path("content").path("transcription").asText());
        assertEquals(3, events.get(4).path("index").asInt());
        assertEquals("pause", events.get(4).path("element").path("content").path("content").asText());
        assertEquals(53.2f,
                (float) events.get(4).path("element").path("content").path("duration").asDouble(), 0.01f);
        assertEquals("done", events.get(5).path("type").asText());
        assertTrue(storageFiles().isEmpty());
    }

    @Test
    void pausesAreKeptOnlyAfterAudienceQuestions() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of(
                "PETER: What do you think?",
                "*TIME TO THINK*",
                "STEWIE: I think it is great.",
                "*TIME TO THINK*",
                "STEWIE: Me too",
                "*TIME*"));
        synthesizeBatchInto(Map.of(
                "What do you think?", "a.wav",
                "I think it is great.", "b.wav",
                "Me too", "c.wav"));

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(5, elements.size(), "three voices, one question pause, trailing floor pause");
        assertEquals("What do you think?", ((Voice) elements.get(0).getContent()).getTranscription());
        assertFalse(elements.get(1).getContent() instanceof Voice, "pause after a question is kept");
        assertEquals(5f, ((Pause) elements.get(1).getContent()).getDuration(), 0.01f);
        assertEquals("I think it is great.", ((Voice) elements.get(2).getContent()).getTranscription());
        assertEquals("Me too", ((Voice) elements.get(3).getContent()).getTranscription(),
                "pauses after statements must be dropped");
        assertFalse(elements.get(4).getContent() instanceof Voice, "short reel ends with a filler pause");
        assertEquals(52.3f, ((Pause) elements.get(4).getContent()).getDuration(), 0.01f);
    }

    @Test
    void consecutivePausesAfterQuestionCollapseAcrossBlankLines() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of(
                "PETER: Can you guess?",
                "",
                "*TIME TO THINK*",
                "*TIME*",
                "",
                "*TIME*",
                "STEWIE: Nope"));
        synthesizeBatchInto(Map.of("Can you guess?", "a.wav", "Nope", "b.wav"));

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(4, elements.size(), "two voices, one collapsed question pause, trailing floor pause");
        assertEquals("Can you guess?", ((Voice) elements.get(0).getContent()).getTranscription());
        assertFalse(elements.get(1).getContent() instanceof Voice, "a blank line keeps the question pause");
        assertEquals(5f, ((Pause) elements.get(1).getContent()).getDuration(), 0.01f);
        assertEquals("Nope", ((Voice) elements.get(2).getContent()).getTranscription());
        assertFalse(elements.get(3).getContent() instanceof Voice, "short reel ends with a filler pause");
        assertEquals(53.2f, ((Pause) elements.get(3).getContent()).getDuration(), 0.01f);
    }

    @Test
    void streamingMatchesNonStreamingPauseFilteringAndIndices() throws Exception {
        List<String> dialogues = List.of(
                "PETER: Hello there!",
                "*TIME*",
                "STEWIE: What do you think?",
                "*TIME*",
                "*TIME*",
                "STEWIE: I agree.");
        synthesizeBatchInto(Map.of(
                "Hello there!", "a.wav",
                "What do you think?", "b.wav",
                "I agree.", "c.wav"));
        when(dialogueService.GenerateDialogues(any())).thenReturn(dialogues);

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));
        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(5, elements.size(), "three voices, one question pause, trailing floor pause");

        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            String[] files = {"a.wav", "b.wav", "c.wav"};
            for (int i = 0; i < files.length; i++) {
                Files.write(storage.resolve(files[i]), RIFF_HEADER);
                consumer.accept(i, new VoiceClip(files[i], wordSeqence()));
            }
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(dialogues, out);
        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(7, events.size(), "dialogues + 5 segments + done");
        for (int i = 0; i < elements.size(); i++) {
            JsonNode segment = events.get(i + 1);
            assertEquals("segment", segment.path("type").asText());
            assertEquals(i, segment.path("index").asInt(), "stream indices must be contiguous");
            Object expected = elements.get(i).getContent();
            JsonNode content = segment.path("element").path("content");
            if (expected instanceof Voice voice) {
                assertEquals(voice.getTranscription(), content.path("transcription").asText());
                assertEquals(voice.getSpeaker(), content.path("speaker").asText());
            } else {
                assertEquals("pause", content.path("content").asText());
                assertEquals(((Pause) expected).getDuration(), (float) content.path("duration").asDouble(), 0.01f);
            }
        }
        assertEquals("done", events.get(6).path("type").asText());
        assertTrue(storageFiles().isEmpty());
    }

    @Test
    void streamEmitsVoiceErrorEventAndDeletesArtifacts() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            throw new VoiceServiceException(
                    "voice TTS stream from http://voice.test/synthesize_batch_stream failed at index 1: "
                            + "synthesis failed: boom");
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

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
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence()));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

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

    @Test
    void shortReelGetsTrailingPauseToReachSixtySeconds() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one"));
        doAnswer(invocation -> {
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            return List.of(new VoiceClip("a.wav", wordSeqence(), 12.5f));
        }).when(voiceService).synthesizeBatch(anyList(), anyList());

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(2, elements.size(), "one voice plus the trailing floor pause");
        assertEquals("Line one", ((Voice) elements.get(0).getContent()).getTranscription());
        Pause filler = (Pause) elements.get(1).getContent();
        assertEquals(47.5f, filler.getDuration(), 0.01f, "filler pause must equal the shortfall");
        assertEquals(60.0, 12.5 + filler.getDuration(), 0.01,
                "the full reel timeline must reach 60 seconds");
    }

    @Test
    void reelMeetingSixtySecondsGetsNoExtraPause() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("Line one", "Line two"));
        doAnswer(invocation -> {
            List<String> lines = invocation.getArgument(0);
            List<VoiceClip> clips = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                String filename = (i == 0 ? "a.wav" : "b.wav");
                Files.write(storage.resolve(filename), RIFF_HEADER);
                clips.add(new VoiceClip(filename, wordSeqence(), 30f));
            }
            return clips;
        }).when(voiceService).synthesizeBatch(anyList(), anyList());

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        List<SequenceElement> elements = reel.getVideoData().getSequence().getSequenceElements();
        assertEquals(2, elements.size(), "a reel that already meets 60s must not be padded");
        assertTrue(elements.get(0).getContent() instanceof Voice);
        assertTrue(elements.get(1).getContent() instanceof Voice);
    }

    @Test
    void emptyReelIsNotPadded() throws Exception {
        when(dialogueService.GenerateDialogues(any())).thenReturn(List.of("", "   ", "PETER:"));

        Reel reel = reelService.createReel(new Prompt("Explain photosynthesis."));

        assertTrue(reel.getVideoData().getSequence().getSequenceElements().isEmpty(),
                "an empty reel has no timeline to pad");
        org.mockito.Mockito.verify(voiceService, org.mockito.Mockito.never()).synthesizeBatch(anyList(), anyList());
    }

    @Test
    void streamFloorIsEmittedAsTrailingSegmentBeforeDoneWithContiguousIndices() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence(), 31.25f));
            Files.write(storage.resolve("b.wav"), RIFF_HEADER);
            consumer.accept(1, new VoiceClip("b.wav", wordSeqence(), 20f));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(List.of("Line one", "Line two"), out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(5, events.size(), "dialogues + 2 voices + trailing floor pause + done");
        assertEquals(0, events.get(1).path("index").asInt());
        assertEquals(1, events.get(2).path("index").asInt());
        assertEquals(2, events.get(3).path("index").asInt(), "trailing pause uses the next index");
        JsonNode pause = events.get(3).path("element").path("content");
        assertEquals("pause", pause.path("content").asText());
        assertEquals(8.75f, (float) pause.path("duration").asDouble(), 0.01f);
        assertEquals("done", events.get(4).path("type").asText());
        assertTrue(storageFiles().isEmpty());
    }

    @Test
    void streamReelMeetingSixtySecondsHasNoTrailingPause() throws Exception {
        doAnswer(invocation -> {
            VoiceService.ClipConsumer consumer = invocation.getArgument(2);
            Files.write(storage.resolve("a.wav"), RIFF_HEADER);
            consumer.accept(0, new VoiceClip("a.wav", wordSeqence(), 60f));
            return null;
        }).when(voiceService).synthesizeBatchStream(anyList(), anyList(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reelService.streamReel(List.of("Line one"), out);

        List<JsonNode> events = parseEvents(out.toByteArray());
        assertEquals(3, events.size(), "dialogues + one segment + done, no filler");
        assertEquals(0, events.get(1).path("index").asInt());
        assertEquals("Line one",
                events.get(1).path("element").path("content").path("transcription").asText());
        assertEquals("done", events.get(2).path("type").asText());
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
        }).when(voiceService).synthesizeBatch(anyList(), anyList());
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
