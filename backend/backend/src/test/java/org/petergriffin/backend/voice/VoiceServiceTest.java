package org.petergriffin.backend.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.petergriffin.backend.sequence.WordSequenceElement;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Network-free tests for the TTS boundary: the JSON from design §3.1 is a
 * literal map and RestTemplate is mocked.
 */
class VoiceServiceTest {

    private static final String VOICE_URL = "http://voice.test";
    private static final String SYNTHESIZE_URL = VOICE_URL + "/synthesize";
    private static final String SYNTHESIZE_BATCH_URL = VOICE_URL + "/synthesize_batch";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void synthesizeWritesIntoStorageAndReturnsResolvablePath(@TempDir Path storage) throws Exception {
        byte[] audio = riffBytes();
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(eq(SYNTHESIZE_URL), any(), eq(Map.class)))
                .thenReturn(ttsResponse(audio));
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        VoiceClip clip = voiceService.synthesize("Hello there.");

        assertTrue(clip.getFilename().endsWith(".wav"), "filename was: " + clip.getFilename());
        assertEquals(0.9f, clip.getDuration(), 0.0001f, "duration must come from the TTS response");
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

    @Test
    void synthesizeBatchWritesEveryResultInInputOrder(@TempDir Path storage) throws Exception {
        byte[] first = riffBytes((byte) 1);
        byte[] second = riffBytes((byte) 2);
        RestTemplate restTemplate = mock(RestTemplate.class);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("results", List.of(ttsResponse(first), ttsResponse(second)));
        when(restTemplate.postForObject(eq(SYNTHESIZE_BATCH_URL), any(), eq(Map.class)))
                .thenReturn(body);
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        List<VoiceClip> clips = voiceService.synthesizeBatch(List.of("First line.", "Second line."));

        assertEquals(2, clips.size());
        assertNotEquals(clips.get(0).getFilename(), clips.get(1).getFilename());
        assertTrue(clips.get(0).getFilename().endsWith(".wav"));
        assertTrue(clips.get(1).getFilename().endsWith(".wav"));
        assertArrayEquals(first, Files.readAllBytes(voiceService.resolve(clips.get(0).getFilename())));
        assertArrayEquals(second, Files.readAllBytes(voiceService.resolve(clips.get(1).getFilename())));
        assertEquals(2, clips.get(0).getWordSeqence().getWordSequenceElements().size());
        assertEquals("Hello", clips.get(0).getWordSeqence().getWordSequenceElements().get(0).getWord());
        assertEquals(0.9f, clips.get(0).getDuration(), 0.0001f, "batch duration must be parsed");
        assertEquals(0.9f, clips.get(1).getDuration(), 0.0001f, "batch duration must be parsed per result");

        ArgumentCaptor<Object> requestBody = ArgumentCaptor.forClass(Object.class);
        verify(restTemplate).postForObject(eq(SYNTHESIZE_BATCH_URL), requestBody.capture(), eq(Map.class));
        assertEquals(
                List.of("First line.", "Second line."),
                ((Map<?, ?>) requestBody.getValue()).get("lines"));
        assertFalse(((Map<?, ?>) requestBody.getValue()).containsKey("speakers"),
                "the default batch overload must omit speakers so TTS voices Peter");
    }

    @Test
    void synthesizeBatchSendsAlignedSpeakersInRequestBody(@TempDir Path storage) throws Exception {
        byte[] audio = riffBytes();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("results", List.of(ttsResponse(audio), ttsResponse(audio)));
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(eq(SYNTHESIZE_BATCH_URL), any(), eq(Map.class)))
                .thenReturn(body);
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        voiceService.synthesizeBatch(List.of("Hey Stewie", "What the deuce?"), List.of("PETER", "STEWIE"));

        ArgumentCaptor<Object> requestBody = ArgumentCaptor.forClass(Object.class);
        verify(restTemplate).postForObject(eq(SYNTHESIZE_BATCH_URL), requestBody.capture(), eq(Map.class));
        Map<?, ?> request = (Map<?, ?>) requestBody.getValue();
        assertEquals(List.of("Hey Stewie", "What the deuce?"), request.get("lines"));
        assertEquals(List.of("PETER", "STEWIE"), request.get("speakers"),
                "speakers must travel in the batch body aligned with lines");
    }

    @Test
    void batchRejectsMismatchedSpeakerCountBeforeAnyRequest(@TempDir Path storage) throws Exception {
        RestTemplate restTemplate = mock(RestTemplate.class);
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> voiceService.synthesizeBatch(
                        List.of("First line.", "Second line."), List.of("PETER")));

        assertEquals("voice", thrown.stage());
        assertTrue(thrown.getMessage().contains("1 speakers for 2 lines"), "message was: " + thrown.getMessage());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void batchParsesPerResultDurationsAndDefaultsMissingToZero(@TempDir Path storage) throws Exception {
        byte[] audio = riffBytes();
        Map<String, Object> first = ttsResponse(audio);
        first.put("duration", 1.25);
        Map<String, Object> second = ttsResponse(audio);
        second.remove("duration");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("results", List.of(first, second));

        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(eq(SYNTHESIZE_BATCH_URL), any(), eq(Map.class)))
                .thenReturn(body);
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        List<VoiceClip> clips = voiceService.synthesizeBatch(List.of("First line.", "Second line."));

        assertEquals(1.25f, clips.get(0).getDuration(), 0.0001f);
        assertEquals(0f, clips.get(1).getDuration(), 0.0001f,
                "a result without duration must default to 0");
    }

    @Test
    void batchFailureDeletesAlreadyWrittenFiles(@TempDir Path storage) throws Exception {
        byte[] audio = riffBytes();
        Map<String, Object> bad = ttsResponse(audio);
        bad.put("media_type", "audio/mpeg");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("results", List.of(ttsResponse(audio), bad));

        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForObject(eq(SYNTHESIZE_BATCH_URL), any(), eq(Map.class)))
                .thenReturn(body);
        VoiceService voiceService = new VoiceService(restTemplate, VOICE_URL, storage.toString());

        VoiceServiceException thrown = assertThrows(
                VoiceServiceException.class,
                () -> voiceService.synthesizeBatch(List.of("First line.", "Second line.")));

        assertEquals("voice", thrown.stage());
        assertTrue(thrown.getMessage().contains("audio/mpeg"), "message was: " + thrown.getMessage());
        try (Stream<Path> files = Files.list(storage)) {
            assertEquals(0, files.count(), "a failed batch must not leave an earlier clip behind");
        }
    }

    @Test
    void synthesizeBatchStreamReadsNdjsonIncrementallyAndWritesInOrder(@TempDir Path storage) throws Exception {
        byte[] first = riffBytes((byte) 1);
        byte[] second = riffBytes((byte) 2);
        String line0 = resultEvent(0, first);
        String line1 = resultEvent(1, second);
        AtomicReference<String> capturedBody = new AtomicReference<>();
        CountDownLatch firstConsumed = new CountDownLatch(1);
        AtomicBoolean overlapped = new AtomicBoolean(false);

        HttpServer server = startStreamServer(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write((line0 + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
                try {
                    overlapped.set(firstConsumed.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                os.write((line1 + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        }, capturedBody);

        try {
            VoiceService voiceService = new VoiceService(
                    mock(RestTemplate.class), streamUrl(server), storage.toString());
            List<Integer> indices = new ArrayList<>();
            List<VoiceClip> clips = new ArrayList<>();

            voiceService.synthesizeBatchStream(
                    List.of("First line.", "Second line."), List.of("PETER", "STEWIE"), (index, clip) -> {
                        indices.add(index);
                        clips.add(clip);
                        firstConsumed.countDown();
                    });

            assertTrue(overlapped.get(), "the first NDJSON line must reach the consumer before the stream ends");
            assertEquals(List.of(0, 1), indices);
            assertEquals(2, clips.size());
            assertNotEquals(clips.get(0).getFilename(), clips.get(1).getFilename());
            assertArrayEquals(first, Files.readAllBytes(voiceService.resolve(clips.get(0).getFilename())));
            assertArrayEquals(second, Files.readAllBytes(voiceService.resolve(clips.get(1).getFilename())));
            assertEquals(2, clips.get(0).getWordSeqence().getWordSequenceElements().size());
            assertEquals("Hello", clips.get(0).getWordSeqence().getWordSequenceElements().get(0).getWord());
            assertEquals(0.9f, clips.get(0).getDuration(), 0.0001f, "stream duration must be parsed");
            assertEquals(0.9f, clips.get(1).getDuration(), 0.0001f, "stream duration must be parsed per event");

            Map<?, ?> request = MAPPER.readValue(capturedBody.get(), Map.class);
            assertEquals(List.of("First line.", "Second line."), request.get("lines"));
            assertEquals(List.of("PETER", "STEWIE"), request.get("speakers"),
                    "speakers must travel in the stream body aligned with lines");
            assertEquals("en", request.get("language"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void synthesizeBatchStreamErrorEventBecomesVoiceFailureAndDeletesWrittenFiles(@TempDir Path storage)
            throws Exception {
        byte[] audio = riffBytes();
        String success = resultEvent(0, audio);
        String failure = MAPPER.writeValueAsString(Map.of("index", 1, "error", "synthesis failed: boom"));
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = startStreamServer(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write((success + "\n" + failure + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        }, capturedBody);

        try {
            VoiceService voiceService = new VoiceService(
                    mock(RestTemplate.class), streamUrl(server), storage.toString());
            List<Integer> indices = new ArrayList<>();

            VoiceServiceException thrown = assertThrows(
                    VoiceServiceException.class,
                    () -> voiceService.synthesizeBatchStream(
                            List.of("First line.", "Second line."), (index, clip) -> indices.add(index)));

            assertEquals("voice", thrown.stage());
            assertTrue(thrown.getMessage().contains("synthesis failed: boom"),
                    "message was: " + thrown.getMessage());
            assertEquals(List.of(0), indices);
            try (Stream<Path> files = Files.list(storage)) {
                assertEquals(0, files.count(), "a streamed voice failure must not leave earlier clips behind");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void synthesizeBatchStreamExtraResultFailsBeforeConsumerAndDeletesWrittenFiles(@TempDir Path storage)
            throws Exception {
        byte[] audio = riffBytes();
        String first = resultEvent(0, audio);
        String extra = resultEvent(1, audio);
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = startStreamServer(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write((first + "\n" + extra + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        }, capturedBody);

        try {
            VoiceService voiceService = new VoiceService(
                    mock(RestTemplate.class), streamUrl(server), storage.toString());
            List<Integer> indices = new ArrayList<>();

            VoiceServiceException thrown = assertThrows(
                    VoiceServiceException.class,
                    () -> voiceService.synthesizeBatchStream(
                            List.of("Only line."), (index, clip) -> indices.add(index)));

            assertEquals("voice", thrown.stage());
            assertTrue(thrown.getMessage().contains("more than 1"),
                    "an extra result must fail loudly, message was: " + thrown.getMessage());
            assertEquals(List.of(0), indices, "an extra result must never reach the consumer");
            try (Stream<Path> files = Files.list(storage)) {
                assertEquals(0, files.count(), "an extra result must delete its clips");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void synthesizeBatchStreamTruncatedResponseFailsAndDeletesWrittenFiles(@TempDir Path storage)
            throws Exception {
        byte[] audio = riffBytes();
        String success = resultEvent(0, audio);
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = startStreamServer(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write((success + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        }, capturedBody);

        try {
            VoiceService voiceService = new VoiceService(
                    mock(RestTemplate.class), streamUrl(server), storage.toString());

            VoiceServiceException thrown = assertThrows(
                    VoiceServiceException.class,
                    () -> voiceService.synthesizeBatchStream(
                            List.of("First line.", "Second line."), (index, clip) -> {
                            }));

            assertTrue(thrown.getMessage().contains("1 of 2"),
                    "a silently truncated stream must fail loudly, message was: " + thrown.getMessage());
            try (Stream<Path> files = Files.list(storage)) {
                assertEquals(0, files.count(), "a truncated stream must delete its partial clips");
            }
        } finally {
            server.stop(0);
        }
    }

    private static String resultEvent(int index, byte[] audio) throws Exception {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("index", index);
        event.put("result", ttsResponse(audio));
        return MAPPER.writeValueAsString(event);
    }

    private static String streamUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @FunctionalInterface
    private interface StreamResponder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private static HttpServer startStreamServer(StreamResponder responder, AtomicReference<String> capturedBody)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/synthesize_batch_stream", exchange -> {
            try {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                responder.respond(exchange);
            } catch (IOException e) {
                // Client disconnected early (for example after a consumer failure); close below.
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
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

    private static byte[] riffBytes(byte marker) {
        byte[] bytes = riffBytes();
        bytes[40] = marker;
        return bytes;
    }
}
