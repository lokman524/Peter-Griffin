package org.petergriffin.backend.reel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Forwards a reel export request to the TTS service's {@code POST /render_reel}
 * endpoint and returns the rendered MP4 bytes. Every failure is a
 * {@link ReelExportException} (stage {@code export}) carrying the renderer's
 * detail and the backend status (renderer 400/422 &rarr; 400, 413 &rarr; 413,
 * other failures &rarr; 502) so the controller can answer with a stage-tagged
 * body.
 *
 * <p>Uses the dedicated {@code exportRestTemplate} bean so a long render is
 * bounded by {@code app.api.export-read-timeout-ms} independently of the
 * voice batch read timeout.
 */
@Service
public class ReelExportService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RestTemplate restTemplate;
    private final String voiceUrl;

    @Autowired
    public ReelExportService(
            @Qualifier("exportRestTemplate") RestTemplate restTemplate,
            @Value("${app.api.voice-url}") String voiceUrl) {
        this.restTemplate = restTemplate;
        this.voiceUrl = voiceUrl;
    }

    public byte[] exportReel(ReelExportRequest request) {
        if (request == null) {
            throw new ReelExportException("export stage failed: request must not be null");
        }
        String url = voiceUrl + "/render_reel";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sequence", request.sequence());
        payload.put("background", request.background());
        payload.put("speed", request.speed());
        payload.put("preserve_pitch", request.preservePitch());

        ResponseEntity<byte[]> response;
        try {
            response = restTemplate.postForEntity(url, payload, byte[].class);
        } catch (RestClientResponseException e) {
            int upstreamStatus = e.getStatusCode().value();
            String detail = errorDetail(e.getResponseBodyAsString());
            throw new ReelExportException("export renderer " + url + " returned HTTP "
                    + upstreamStatus + (detail.isBlank() ? "" : ": " + detail),
                    mapStatus(upstreamStatus), e);
        } catch (RestClientException e) {
            throw new ReelExportException(
                    "export request to " + url + " failed: " + e.getMessage(), e);
        }
        if (response == null) {
            throw new ReelExportException("export renderer " + url + " returned no response");
        }
        if (!response.getStatusCode().is2xxSuccessful()) {
            int upstreamStatus = response.getStatusCode().value();
            throw new ReelExportException("export renderer " + url + " returned HTTP "
                    + upstreamStatus, mapStatus(upstreamStatus));
        }
        byte[] body = response.getBody();
        if (body == null || body.length == 0) {
            throw new ReelExportException("export renderer " + url + " returned an empty MP4");
        }
        MediaType contentType = response.getHeaders().getContentType();
        if (contentType == null
                || !"video".equalsIgnoreCase(contentType.getType())
                || !"mp4".equalsIgnoreCase(contentType.getSubtype())) {
            throw new ReelExportException("export renderer " + url + " returned content type "
                    + contentType + " instead of video/mp4");
        }
        return body;
    }

    /** Map renderer input errors to backend statuses; upstream failures stay 502. */
    private static HttpStatus mapStatus(int upstreamStatus) {
        if (upstreamStatus == 413) {
            return HttpStatus.PAYLOAD_TOO_LARGE;
        }
        if (upstreamStatus == 400 || upstreamStatus == 422) {
            return HttpStatus.BAD_REQUEST;
        }
        return HttpStatus.BAD_GATEWAY;
    }

    /** Pull FastAPI's `{"detail": "..."}` message out of an error body, if present. */
    private static String errorDetail(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode node = MAPPER.readTree(body);
            if (node != null && node.hasNonNull("detail")) {
                JsonNode detail = node.get("detail");
                return detail.isTextual() ? detail.asText() : detail.toString();
            }
        } catch (Exception ignored) {
            // Fall back to the raw body below.
        }
        return body.length() > 300 ? body.substring(0, 300) : body;
    }
}
