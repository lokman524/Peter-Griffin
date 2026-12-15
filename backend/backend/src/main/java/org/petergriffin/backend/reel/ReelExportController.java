package org.petergriffin.backend.reel;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Server-side reel MP4 export: validates the browser's reel payload and
 * returns {@code video/mp4} bytes from the TTS renderer.
 *
 * <p>Request body: {@code {reel: {videoData: {sequence: {sequenceElements:
 * [...]}}}, background?: "default"|"minecraft", speed?: 1.5,
 * preservePitch?: true}}. Invalid input is a 400 with the same stage-tagged
 * JSON shape as other reel errors; renderer/transport failures are 502
 * {"stage":"export","message":...}.
 */
@RestController
@RequestMapping(path = "api/v1/reel")
public class ReelExportController {

    private static final Set<String> BACKGROUNDS = Set.of("default", "minecraft");
    private static final double DEFAULT_SPEED = 1.5;
    private static final double MIN_SPEED = 1.0;
    private static final double MAX_SPEED = 2.0;
    private static final String EXPORT_FILENAME = "family-guy-reel.mp4";

    private final ReelExportService reelExportService;

    @Autowired
    public ReelExportController(ReelExportService reelExportService) {
        this.reelExportService = reelExportService;
    }

    @PostMapping(path = "/export")
    public ResponseEntity<byte[]> exportReel(@RequestBody(required = false) JsonNode body) {
        ReelExportRequest request = parseRequest(body);
        byte[] mp4;
        try {
            mp4 = reelExportService.exportReel(request);
        } catch (ReelExportException e) {
            throw e;
        } catch (Exception e) {
            throw new ReelExportException(
                    "export stage failed: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                    e);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("video/mp4"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + EXPORT_FILENAME + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(mp4);
    }

    @ExceptionHandler(InvalidExportRequestException.class)
    public ResponseEntity<Object> invalidRequest(InvalidExportRequestException e) {
        return failure(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(ReelExportException.class)
    public ResponseEntity<Object> exportFailure(ReelExportException e) {
        return failure(e.status(), e.getMessage());
    }

    /**
     * Validate each sequence element at the boundary: an object element with an
     * object {@code content} that is either a finite non-negative pause
     * {@code duration} or a voice element with non-empty string
     * {@code audioData} and an optional well-shaped {@code wordSeqence}.
     */
    private static void validateSequenceElements(JsonNode elements) {
        int index = 0;
        for (JsonNode element : elements) {
            String label = "reel.videoData.sequence.sequenceElements[" + index + "]";
            if (element == null || !element.isObject()) {
                throw new InvalidExportRequestException(label + " must be an object");
            }
            JsonNode content = element.get("content");
            if (content == null || !content.isObject()) {
                throw new InvalidExportRequestException(label + ".content must be an object");
            }
            JsonNode duration = content.get("duration");
            if (duration != null && !duration.isNull()) {
                if (!duration.isNumber()
                        || !Double.isFinite(duration.doubleValue())
                        || duration.doubleValue() < 0) {
                    throw new InvalidExportRequestException(
                            label + ".content.duration must be a non-negative number");
                }
            } else {
                JsonNode audioData = content.get("audioData");
                if (audioData == null || !audioData.isTextual() || audioData.asText().isEmpty()) {
                    throw new InvalidExportRequestException(label
                            + ".content must have a non-negative duration or a non-empty audioData string");
                }
                validateWordSequence(content.get("wordSeqence"), label);
            }
            index++;
        }
    }

    private static void validateWordSequence(JsonNode wordSeqence, String label) {
        if (wordSeqence == null || wordSeqence.isNull()) {
            return;
        }
        if (!wordSeqence.isObject()) {
            throw new InvalidExportRequestException(label + ".content.wordSeqence must be an object");
        }
        JsonNode wordElements = wordSeqence.get("wordSequenceElements");
        if (wordElements == null || wordElements.isNull()) {
            return;
        }
        if (!wordElements.isArray()) {
            throw new InvalidExportRequestException(
                    label + ".content.wordSeqence.wordSequenceElements must be an array");
        }
        int wordIndex = 0;
        for (JsonNode word : wordElements) {
            String wordLabel = label + ".content.wordSeqence.wordSequenceElements[" + wordIndex + "]";
            if (word == null || !word.isObject()) {
                throw new InvalidExportRequestException(wordLabel + " must be an object");
            }
            JsonNode text = word.get("word");
            if (text == null || !text.isTextual()) {
                throw new InvalidExportRequestException(wordLabel + ".word must be a string");
            }
            for (String field : new String[] {"start", "end"}) {
                JsonNode value = word.get(field);
                if (value == null || !value.isNumber() || !Double.isFinite(value.doubleValue())) {
                    throw new InvalidExportRequestException(
                            wordLabel + "." + field + " must be a finite number");
                }
            }
            wordIndex++;
        }
    }

    private static ReelExportRequest parseRequest(JsonNode body) {
        if (body == null || body.isNull() || !body.isObject()) {
            throw new InvalidExportRequestException(
                    "request body must be a JSON object with a reel");
        }
        JsonNode reel = body.get("reel");
        if (reel == null || !reel.isObject()) {
            throw new InvalidExportRequestException("reel must be an object");
        }
        JsonNode videoData = reel.get("videoData");
        if (videoData == null || !videoData.isObject()) {
            throw new InvalidExportRequestException("reel.videoData must be an object");
        }
        JsonNode sequence = videoData.get("sequence");
        if (sequence == null || !sequence.isObject()) {
            throw new InvalidExportRequestException("reel.videoData.sequence must be an object");
        }
        JsonNode elements = sequence.get("sequenceElements");
        if (elements == null || !elements.isArray() || elements.isEmpty()) {
            throw new InvalidExportRequestException(
                    "reel.videoData.sequence.sequenceElements must be a non-empty array");
        }
        validateSequenceElements(elements);

        String background = "default";
        JsonNode backgroundNode = body.get("background");
        if (backgroundNode != null && !backgroundNode.isNull()) {
            if (!backgroundNode.isTextual() || !BACKGROUNDS.contains(backgroundNode.asText())) {
                throw new InvalidExportRequestException(
                        "background must be \"default\" or \"minecraft\"");
            }
            background = backgroundNode.asText();
        }

        double speed = DEFAULT_SPEED;
        JsonNode speedNode = body.get("speed");
        if (speedNode != null && !speedNode.isNull()) {
            if (!speedNode.isNumber()) {
                throw new InvalidExportRequestException(
                        "speed must be a number between " + MIN_SPEED + " and " + MAX_SPEED);
            }
            speed = speedNode.doubleValue();
            if (!Double.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
                throw new InvalidExportRequestException(
                        "speed must be a number between " + MIN_SPEED + " and " + MAX_SPEED);
            }
        }

        boolean preservePitch = true;
        JsonNode pitchNode = body.get("preservePitch");
        if (pitchNode != null && !pitchNode.isNull()) {
            if (!pitchNode.isBoolean()) {
                throw new InvalidExportRequestException("preservePitch must be a boolean");
            }
            preservePitch = pitchNode.booleanValue();
        }

        return new ReelExportRequest(elements, background, speed, preservePitch);
    }

    /** Stage-tagged failure body; matches the other reel error responses. */
    private static ResponseEntity<Object> failure(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stage", "export");
        body.put("message", message == null || message.isBlank() ? "export stage failed" : message);
        return ResponseEntity.status(status).body(body);
    }

    private static final class InvalidExportRequestException extends RuntimeException {
        InvalidExportRequestException(String message) {
            super(message);
        }
    }
}
