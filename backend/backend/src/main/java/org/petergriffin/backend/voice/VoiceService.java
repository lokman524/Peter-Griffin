package org.petergriffin.backend.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.petergriffin.backend.sequence.WordSeqence;
import org.petergriffin.backend.sequence.WordSequenceElement;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Talks to the TTS service (`/synthesize`, `/synthesize_batch`,
 * `/synthesize_batch_stream`) and owns the audio lifecycle under VOICE_STORAGE:
 *
 * - synthesize()/synthesizeBatch() write VOICE_STORAGE/&lt;uuid&gt;.wav and
 *   return the storage-relative name plus the word timings,
 * - synthesizeBatchStream() consumes the NDJSON stream and hands each clip to
 *   the caller in order as it arrives,
 * - resolve() turns that name into an absolute path (never the working directory),
 * - deleteArtifact() removes a file and never throws, so cleanup cannot mask
 *   the original failure.
 *
 * The read timeout is shared by the RestTemplate batch call and the stream
 * socket: 300 s by default so a CPU-fallback `/synthesize_batch` of ~17 lines
 * (~10 s each) is not cut off as a whole.
 */
@Service
public class VoiceService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Receives each streamed clip in input order; the consumer may write to the client. */
    @FunctionalInterface
    public interface ClipConsumer {
        void accept(int index, VoiceClip clip) throws IOException;
    }

    private final RestTemplate restTemplate;
    private final String voiceUrl;
    private final String voiceStoragePath;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;

    @Autowired
    public VoiceService(
            RestTemplate restTemplate,
            @Value("${app.api.voice-url}") String voiceUrl,
            @Value("${app.api.voice-storage-path}") String voiceStoragePath,
            @Value("${app.api.voice-connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${app.api.voice-read-timeout-ms:300000}") int readTimeoutMs) {
        this.restTemplate = restTemplate;
        this.voiceUrl = voiceUrl;
        this.voiceStoragePath = voiceStoragePath;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        Path storage = Paths.get(voiceStoragePath).toAbsolutePath().normalize();
        try {
            Files.createDirectories(storage);
        } catch (IOException e) {
            throw new VoiceServiceException(
                    "voice storage directory " + storage + " could not be created: " + e.getMessage(), e);
        }
    }

    public VoiceService(RestTemplate restTemplate, String voiceUrl, String voiceStoragePath) {
        this(restTemplate, voiceUrl, voiceStoragePath, 5000, 300000);
    }

    /**
     * Sends one line of dialogue to the TTS service and stores the returned WAV.
     *
     * @return the storage-relative file name and the clip-relative word timings
     * @throws VoiceServiceException on any HTTP, decoding or file failure; a
     *         partially written file is deleted before it is thrown
     */
    @SuppressWarnings("unchecked")
    public VoiceClip synthesize(String text) {
        String filename = UUID.randomUUID().toString() + ".wav";
        Path target = resolve(filename);
        String url = voiceUrl + "/synthesize";

        try {
            Map<String, Object> response = restTemplate.postForObject(url, Map.of("text", text), Map.class);
            if (response == null) {
                throw new VoiceServiceException("voice TTS response from " + url + " was empty");
            }
            byte[] audioData = decodeAudio(response, url);
            Files.write(target, audioData);
            return new VoiceClip(
                    filename,
                    toWordSeqence(response.get("words")),
                    toSeconds(response.get("duration")));
        } catch (VoiceServiceException e) {
            deleteArtifact(target);
            throw e;
        } catch (RestClientException e) {
            deleteArtifact(target);
            throw new VoiceServiceException("voice TTS request to " + url + " failed: " + e.getMessage(), e);
        } catch (IOException e) {
            deleteArtifact(target);
            throw new VoiceServiceException(
                    "voice audio file " + target + " could not be written: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            deleteArtifact(target);
            throw new VoiceServiceException("voice response from " + url + " was invalid: " + e.getMessage(), e);
        }
    }

    /**
     * Sends a batch of dialogue lines to the TTS service and stores every
     * returned WAV under VOICE_STORAGE, preserving input order. Every line is
     * voiced by the TTS service's default speaker (PETER).
     *
     * @return one clip per input line, in input order
     * @throws VoiceServiceException on any HTTP, decoding, count or file
     *         failure; every file this call wrote is deleted before it is thrown
     */
    public List<VoiceClip> synthesizeBatch(List<String> lines) {
        return synthesizeBatch(lines, null);
    }

    /**
     * Sends a batch of dialogue lines with one speaker per line (`PETER` /
     * `STEWIE`) to the TTS service and stores every returned WAV under
     * VOICE_STORAGE, preserving input order. A null speaker list omits the
     * `speakers` field, so the TTS service voices every line as PETER.
     *
     * @return one clip per input line, in input order
     * @throws VoiceServiceException on any HTTP, decoding, count, speaker or
     *         file failure; every file this call wrote is deleted before it is thrown
     */
    @SuppressWarnings("unchecked")
    public List<VoiceClip> synthesizeBatch(List<String> lines, List<String> speakers) {
        if (lines == null || lines.isEmpty()) {
            throw new VoiceServiceException("voice batch request must contain at least one line");
        }
        validateSpeakers(lines, speakers);
        String url = voiceUrl + "/synthesize_batch";
        List<Path> written = new ArrayList<>();
        List<VoiceClip> clips = new ArrayList<>();
        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("lines", lines);
        requestBody.put("language", "en");
        if (speakers != null) {
            requestBody.put("speakers", speakers);
        }

        try {
            Map<String, Object> response = restTemplate.postForObject(
                    url, requestBody, Map.class);
            if (response == null) {
                throw new VoiceServiceException("voice TTS response from " + url + " was empty");
            }
            Object rawResults = response.get("results");
            if (!(rawResults instanceof List)) {
                throw new VoiceServiceException(
                        "voice TTS response from " + url + " carried no results list");
            }
            List<Object> results = (List<Object>) rawResults;
            if (results.size() != lines.size()) {
                throw new VoiceServiceException(
                        "voice TTS response from " + url + " returned " + results.size()
                                + " results for " + lines.size() + " lines");
            }
            for (Object entry : results) {
                if (!(entry instanceof Map)) {
                    throw new VoiceServiceException(
                            "voice TTS response from " + url + " contained a non-object batch result");
                }
                Map<String, Object> result = (Map<String, Object>) entry;
                byte[] audioData = decodeAudio(result, url);
                String filename = UUID.randomUUID().toString() + ".wav";
                Path target = resolve(filename);
                try {
                    Files.write(target, audioData);
                } catch (IOException e) {
                    deleteArtifact(target);
                    throw new VoiceServiceException(
                            "voice audio file " + target + " could not be written: " + e.getMessage(), e);
                }
                written.add(target);
                clips.add(new VoiceClip(
                        filename,
                        toWordSeqence(result.get("words")),
                        toSeconds(result.get("duration"))));
            }
            return clips;
        } catch (VoiceServiceException e) {
            deleteArtifacts(written);
            throw e;
        } catch (RestClientException e) {
            deleteArtifacts(written);
            throw new VoiceServiceException("voice TTS request to " + url + " failed: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            deleteArtifacts(written);
            throw new VoiceServiceException("voice response from " + url + " was invalid: " + e.getMessage(), e);
        }
    }

    /**
     * Streams a batch from `{VOICE_URL}/synthesize_batch_stream` (NDJSON) and
     * writes each clip to VOICE_STORAGE as it arrives, invoking {@code consumer}
     * in input order. Every clip still goes through the same media-type/base64/
     * RIFF validation as the non-streaming batch.
     *
     * @throws VoiceServiceException on any TTS HTTP/protocol/validation/file
     *         failure or a truncated stream; files this call wrote are deleted
     * @throws IOException if the consumer fails while writing to the caller
     *         (for example a client disconnect); files this call wrote are deleted
     */
    public void synthesizeBatchStream(List<String> lines, ClipConsumer consumer) throws IOException {
        synthesizeBatchStream(lines, null, consumer);
    }

    /**
     * Streams a batch with one speaker per line (`PETER` / `STEWIE`). A null
     * speaker list omits the `speakers` field, so the TTS service voices every
     * line as PETER.
     *
     * @throws VoiceServiceException on any TTS HTTP/protocol/validation/file
     *         failure or a truncated stream; files this call wrote are deleted
     * @throws IOException if the consumer fails while writing to the caller
     *         (for example a client disconnect); files this call wrote are deleted
     */
    @SuppressWarnings("unchecked")
    public void synthesizeBatchStream(List<String> lines, List<String> speakers, ClipConsumer consumer)
            throws IOException {
        if (lines == null || lines.isEmpty()) {
            throw new VoiceServiceException("voice batch request must contain at least one line");
        }
        validateSpeakers(lines, speakers);
        if (consumer == null) {
            throw new VoiceServiceException("voice stream consumer must not be null");
        }
        String url = voiceUrl + "/synthesize_batch_stream";
        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("lines", lines);
        requestBody.put("language", "en");
        if (speakers != null) {
            requestBody.put("speakers", speakers);
        }
        byte[] payload;
        try {
            payload = MAPPER.writeValueAsBytes(requestBody);
        } catch (IOException e) {
            throw new VoiceServiceException("voice stream request to " + url + " could not be encoded", e);
        }

        List<Path> written = new ArrayList<>();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/x-ndjson");
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int responseCode = conn.getResponseCode();
            if (responseCode < 200 || responseCode >= 300) {
                String detail = readBody(conn, responseCode);
                throw new VoiceServiceException("voice TTS stream from " + url + " returned HTTP "
                        + responseCode + (detail.isBlank() ? "" : ": " + detail));
            }
            InputStream stream = conn.getInputStream();
            if (stream == null) {
                throw new VoiceServiceException("voice TTS stream from " + url + " carried no body");
            }

            int expectedIndex = 0;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    Map<String, Object> event;
                    try {
                        event = MAPPER.readValue(line, Map.class);
                    } catch (IOException e) {
                        throw new VoiceServiceException(
                                "voice TTS stream from " + url + " carried invalid JSON: " + e.getMessage(), e);
                    }
                    if (event == null) {
                        throw new VoiceServiceException(
                                "voice TTS stream from " + url + " carried a null event");
                    }
                    Object error = event.get("error");
                    if (error != null) {
                        Object failingIndex = event.get("index");
                        throw new VoiceServiceException("voice TTS stream from " + url
                                + " failed at index " + failingIndex + ": " + error);
                    }
                    Object rawIndex = event.get("index");
                    if (!(rawIndex instanceof Number)
                            || ((Number) rawIndex).doubleValue() != expectedIndex) {
                        throw new VoiceServiceException("voice TTS stream from " + url
                                + " returned index " + rawIndex + " when " + expectedIndex + " was expected");
                    }
                    if (expectedIndex >= lines.size()) {
                        throw new VoiceServiceException("voice TTS stream from " + url
                                + " returned more than " + lines.size() + " results");
                    }
                    Object rawResult = event.get("result");
                    if (!(rawResult instanceof Map)) {
                        throw new VoiceServiceException("voice TTS stream from " + url
                                + " carried no result object at index " + expectedIndex);
                    }
                    Map<String, Object> result = (Map<String, Object>) rawResult;
                    byte[] audioData = decodeAudio(result, url);
                    String filename = UUID.randomUUID().toString() + ".wav";
                    Path target = resolve(filename);
                    try {
                        Files.write(target, audioData);
                    } catch (IOException e) {
                        deleteArtifact(target);
                        throw new VoiceServiceException(
                                "voice audio file " + target + " could not be written: " + e.getMessage(), e);
                    }
                    written.add(target);
                    VoiceClip clip = new VoiceClip(
                            filename,
                            toWordSeqence(result.get("words")),
                            toSeconds(result.get("duration")));
                    try {
                        consumer.accept(expectedIndex, clip);
                    } catch (IOException e) {
                        throw new ConsumerIOException(e);
                    }
                    expectedIndex++;
                }
            }
            if (expectedIndex != lines.size()) {
                throw new VoiceServiceException("voice TTS stream from " + url + " ended after "
                        + expectedIndex + " of " + lines.size() + " results");
            }
        } catch (ConsumerIOException e) {
            deleteArtifacts(written);
            throw (IOException) e.getCause();
        } catch (VoiceServiceException e) {
            deleteArtifacts(written);
            throw e;
        } catch (IOException e) {
            deleteArtifacts(written);
            throw new VoiceServiceException("voice TTS request to " + url + " failed: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            deleteArtifacts(written);
            throw new VoiceServiceException("voice response from " + url + " was invalid: " + e.getMessage(), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static final class ConsumerIOException extends IOException {
        ConsumerIOException(IOException cause) {
            super(cause);
        }
    }

    /**
     * A provided speaker list must align 1:1 with the lines; a mismatch is a
     * voice-stage failure before any HTTP request is made.
     */
    private static void validateSpeakers(List<String> lines, List<String> speakers) {
        if (speakers != null && speakers.size() != lines.size()) {
            throw new VoiceServiceException("voice batch request carried " + speakers.size()
                    + " speakers for " + lines.size() + " lines");
        }
    }

    private String readBody(HttpURLConnection conn, int responseCode) throws IOException {
        InputStream stream = responseCode >= 200 && responseCode < 300
                ? conn.getInputStream()
                : conn.getErrorStream();
        if (stream == null) {
            return "";
        }
        StringBuilder body = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                body.append(line);
            }
        }
        return body.toString();
    }

    private void deleteArtifacts(List<Path> paths) {
        for (Path path : paths) {
            deleteArtifact(path);
        }
    }

    /**
     * Resolves a storage-relative file name against VOICE_STORAGE. This is the
     * only place that knows where audio lives; a bare file name must never be
     * resolved against the working directory, and a name that would escape the
     * storage root (`..`, an absolute path) is rejected.
     */
    public Path resolve(String filename) {
        Path root = Paths.get(voiceStoragePath).toAbsolutePath().normalize();
        if (filename == null || filename.isBlank()) {
            throw new VoiceServiceException("voice artifact name must not be blank");
        }
        Path resolved = root.resolve(filename).normalize();
        if (resolved.equals(root) || !resolved.startsWith(root)) {
            throw new VoiceServiceException(
                    "voice artifact name " + filename + " resolves outside the voice storage directory " + root);
        }
        return resolved;
    }

    /**
     * Deletes one produced artifact. Idempotent; a failure is logged, never thrown,
     * because cleanup runs in a finally block.
     */
    public void deleteArtifact(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            System.out.println("Voice artifact " + path + " could not be deleted: " + e.getMessage());
        }
    }

    /**
     * Extracts and validates the audio payload: the declared type must be
     * `audio/wav` and the bytes must actually start with a RIFF/WAVE header, so
     * a TTS regression cannot be stored as a playable-looking `.wav`.
     */
    private byte[] decodeAudio(Map<?, ?> response, String url) {
        Object mediaType = response.get("media_type");
        if (!"audio/wav".equals(mediaType)) {
            throw new VoiceServiceException(
                    "voice TTS response from " + url + " declared media_type " + mediaType
                            + " instead of audio/wav");
        }
        Object audioBase64 = response.get("audio_base64");
        if (!(audioBase64 instanceof String) || ((String) audioBase64).isBlank()) {
            throw new VoiceServiceException("voice TTS response from " + url + " carried no audio_base64 payload");
        }
        byte[] audioData;
        try {
            audioData = Base64.getDecoder().decode((String) audioBase64);
        } catch (IllegalArgumentException e) {
            throw new VoiceServiceException(
                    "voice TTS response from " + url + " carried audio_base64 that is not valid base64", e);
        }
        if (!isWav(audioData)) {
            throw new VoiceServiceException(
                    "voice TTS response from " + url + " declared " + mediaType
                            + " but the payload has no RIFF/WAVE header");
        }
        return audioData;
    }

    private boolean isWav(byte[] audioData) {
        return audioData.length > 12
                && audioData[0] == 'R' && audioData[1] == 'I' && audioData[2] == 'F' && audioData[3] == 'F'
                && audioData[8] == 'W' && audioData[9] == 'A' && audioData[10] == 'V' && audioData[11] == 'E';
    }

    @SuppressWarnings("unchecked")
    private WordSeqence toWordSeqence(Object words) {
        WordSeqence wordSeqence = new WordSeqence();
        if (!(words instanceof List)) {
            return wordSeqence;
        }
        for (Object entry : (List<Object>) words) {
            if (!(entry instanceof Map)) {
                continue;
            }
            Map<String, Object> word = (Map<String, Object>) entry;
            Object label = word.get("word");
            if (label == null) {
                continue;
            }
            wordSeqence.addToWordSequence(new WordSequenceElement(
                    label.toString(),
                    toSeconds(word.get("start")),
                    toSeconds(word.get("end"))));
        }
        return wordSeqence;
    }

    private float toSeconds(Object value) {
        return value instanceof Number ? ((Number) value).floatValue() : 0f;
    }
}
