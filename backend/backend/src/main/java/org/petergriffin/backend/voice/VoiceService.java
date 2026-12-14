package org.petergriffin.backend.voice;

import org.petergriffin.backend.sequence.WordSeqence;
import org.petergriffin.backend.sequence.WordSequenceElement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Talks to the TTS service (POST {VOICE_URL}/synthesize) and owns the audio
 * lifecycle under VOICE_STORAGE:
 *
 * - synthesize() writes VOICE_STORAGE/&lt;uuid&gt;.wav and returns the
 *   storage-relative name plus the word timings,
 * - resolve() turns that name into an absolute path (never the working directory),
 * - deleteArtifact() removes a file and never throws, so cleanup cannot mask
 *   the original failure.
 */
@Service
public class VoiceService {

    private final RestTemplate restTemplate;
    private final String voiceUrl;
    private final String voiceStoragePath;

    public VoiceService(
            RestTemplate restTemplate,
            @Value("${app.api.voice-url}") String voiceUrl,
            @Value("${app.api.voice-storage-path}") String voiceStoragePath) {
        this.restTemplate = restTemplate;
        this.voiceUrl = voiceUrl;
        this.voiceStoragePath = voiceStoragePath;
        Path storage = Paths.get(voiceStoragePath).toAbsolutePath().normalize();
        try {
            Files.createDirectories(storage);
        } catch (IOException e) {
            throw new VoiceServiceException(
                    "voice storage directory " + storage + " could not be created: " + e.getMessage(), e);
        }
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
            return new VoiceClip(filename, toWordSeqence(response.get("words")));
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
