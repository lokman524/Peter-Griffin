package org.petergriffin.backend.voice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.petergriffin.backend.sequence.WordSequenceElement;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Network-free tests for the TTS boundary: the JSON from design §3.1 is a
 * literal map and RestTemplate is mocked.
 */
class VoiceServiceTest {

    private static final String VOICE_URL = "http://voice.test";
    private static final String SYNTHESIZE_URL = VOICE_URL + "/synthesize";

    @Test
    void synthesizeWritesIntoStorageAndReturnsResolvablePath(@TempDir Path storage) throws Exception {
        byte[] audio = riffBytes();
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(eq(SYNTHESIZE_URL), any(), eq(Map.class)))
                .thenReturn(ttsResponse(audio));
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        VoiceClip clip = voiceService.synthesize("Hello there.");

        assertTrue(clip.getFilename().endsWith(".wav"), "filename was: " + clip.getFilename());
        Path resolved = voiceService.resolve(clip.getFilename());
        assertEquals(
                storage.toAbsolutePath().normalize().resolve(clip.getFilename()),
                resolved,
                "the filename must resolve under VOICE_STORAGE, not the working directory");
        assertTrue(Files.isRegularFile(resolved), "synthesize must write " + resolved);
        assertArrayEquals(audio, Files.readAllBytes(resolved), "stored bytes must be the decoded base64");

        List<WordSequenceElement> words = clip.getWordSeqence().getWordSequenceElements();
        assertEquals(2, words.size(), "words must map 1:1");
        assertEquals("Hello", words.get(0).getWord());
        assertEquals(0.0f, words.get(0).getStart());
        assertEquals(0.42f, words.get(0).getEnd());
        assertEquals("there.", words.get(1).getWord());
        assertEquals(0.42f, words.get(1).getStart());
        assertEquals(0.9f, words.get(1).getEnd());

        ArgumentCaptor<Object> requestBody = ArgumentCaptor.forClass(Object.class);
        verify(restTemplate).postForObject(eq(SYNTHESIZE_URL), requestBody.capture(), eq(Map.class));
        assertEquals("Hello there.", ((Map<?, ?>) requestBody.getValue()).get("text"));
    }

    @Test
    void httpFailureBecomesStageTaggedError(@TempDir Path storage) throws Exception {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(eq(SYNTHESIZE_URL), any(), eq(Map.class)))
                .thenThrow(new ResourceAccessException("I/O error: Read timed out"));
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> voiceService.synthesize("Hello there."));

        assertEquals("voice", thrown.stage());
        assertTrue(thrown.getMessage().contains("Read timed out"), "message was: " + thrown.getMessage());
        try (Stream<Path> files = Files.list(storage)) {
            assertEquals(0, files.count(), "a failed synthesis must not leave a partial file behind");
        }
    }

    private static Map<String, Object> ttsResponse(byte[] audio) {
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("word", "Hello");
        hello.put("start", 0.0);
        hello.put("end", 0.42);

        Map<String, Object> there = new LinkedHashMap<>();
        there.put("word", "there.");
        there.put("start", 0.42);
        there.put("end", 0.9);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("audio_base64", Base64.getEncoder().encodeToString(audio));
        body.put("media_type", "audio/wav");
        body.put("duration", 0.9);
        body.put("words", List.of(hello, there));
        return body;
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
