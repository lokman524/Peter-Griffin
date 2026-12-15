package org.petergriffin.backend.reel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;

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
 * Network-free tests for the TTS renderer boundary: RestTemplate is mocked
 * and the JSON payload is captured from the request map.
 */
class ReelExportServiceTest {

    private static final String VOICE_URL = "http://voice.test";
    private static final String RENDER_URL = VOICE_URL + "/render_reel";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] MP4 = new byte[] {0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'm', 'p', '4', '2'};

    @Test
    void exportForwardsPayloadAndReturnsMp4Bytes() throws Exception {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType("video/mp4"))
                        .body(MP4));
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);
        JsonNode sequence = MAPPER.readTree(
                "[{\"content\":{\"content\":\"pause\",\"duration\":1}}]");
        ReelExportRequest request = new ReelExportRequest(sequence, "minecraft", 1.0, false);

        byte[] result = service.exportReel(request);

        assertArrayEquals(MP4, result);
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(restTemplate).postForEntity(eq(RENDER_URL), body.capture(), eq(byte[].class));
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> payload = (java.util.Map<String, Object>) body.getValue();
        assertEquals(sequence, payload.get("sequence"));
        assertEquals("minecraft", payload.get("background"));
        assertEquals(1.0, payload.get("speed"));
        assertEquals(false, payload.get("preserve_pitch"));
    }

    @Test
    void rendererHttpFailureBecomesExportStageErrorWithDetail() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenThrow(HttpServerErrorException.create(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Internal Server Error",
                        HttpHeaders.EMPTY,
                        "{\"detail\":\"render failed: boom\"}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

        ReelExportException thrown = assertThrows(
                ReelExportException.class,
                () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

        assertEquals("export", thrown.stage());
        assertEquals(HttpStatus.BAD_GATEWAY, thrown.status());
        assertTrue(thrown.getMessage().contains("HTTP 500"), "message was: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("render failed: boom"),
                "message was: " + thrown.getMessage());
    }

    @Test
    void rendererBadRequestAndUnprocessableMapTo400() {
        for (HttpStatus upstream : new HttpStatus[] {
                HttpStatus.BAD_REQUEST, HttpStatus.UNPROCESSABLE_ENTITY}) {
            RestTemplate restTemplate = mock(RestTemplate.class);
            when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                    .thenThrow(HttpClientErrorException.create(
                            upstream,
                            upstream.getReasonPhrase(),
                            HttpHeaders.EMPTY,
                            "{\"detail\":\"bad audio payload\"}".getBytes(StandardCharsets.UTF_8),
                            StandardCharsets.UTF_8));
            ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

            ReelExportException thrown = assertThrows(
                    ReelExportException.class,
                    () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

            assertEquals("export", thrown.stage());
            assertEquals(HttpStatus.BAD_REQUEST, thrown.status());
            assertTrue(thrown.getMessage().contains("HTTP " + upstream.value()),
                    "message was: " + thrown.getMessage());
            assertTrue(thrown.getMessage().contains("bad audio payload"),
                    "message was: " + thrown.getMessage());
        }
    }

    @Test
    void rendererPayloadTooLargeMapsTo413() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.valueOf(413),
                        "Payload Too Large",
                        HttpHeaders.EMPTY,
                        "{\"detail\":\"sequence audio is too large\"}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

        ReelExportException thrown = assertThrows(
                ReelExportException.class,
                () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

        assertEquals("export", thrown.stage());
        assertEquals(HttpStatus.valueOf(413), thrown.status());
        assertTrue(thrown.getMessage().contains("HTTP 413"), "message was: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("too large"), "message was: " + thrown.getMessage());
    }

    @Test
    void rendererTransportFailureBecomesExportStageError() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenThrow(new ResourceAccessException("I/O error: Read timed out"));
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

        ReelExportException thrown = assertThrows(
                ReelExportException.class,
                () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

        assertEquals("export", thrown.stage());
        assertEquals(HttpStatus.BAD_GATEWAY, thrown.status());
        assertTrue(thrown.getMessage().contains("Read timed out"),
                "message was: " + thrown.getMessage());
    }

    @Test
    void non2xxResponseBodyIsRejectedAsExportStageError() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"detail\":\"bad background\"}".getBytes(StandardCharsets.UTF_8)));
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

        ReelExportException thrown = assertThrows(
                ReelExportException.class,
                () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

        assertEquals("export", thrown.stage());
        assertTrue(thrown.getMessage().contains("HTTP 400"), "message was: " + thrown.getMessage());
    }

    @Test
    void emptyBodyIsRejectedAsExportStageError() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok().contentType(MediaType.parseMediaType("video/mp4")).build());
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

        ReelExportException thrown = assertThrows(
                ReelExportException.class,
                () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

        assertEquals("export", thrown.stage());
        assertTrue(thrown.getMessage().contains("empty MP4"), "message was: " + thrown.getMessage());
    }

    @Test
    void wrongContentTypeIsRejectedAsExportStageError() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.postForEntity(eq(RENDER_URL), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(MP4));
        ReelExportService service = new ReelExportService(restTemplate, VOICE_URL);

        ReelExportException thrown = assertThrows(
                ReelExportException.class,
                () -> service.exportReel(new ReelExportRequest(pauseSequence(), "default", 1.5, true)));

        assertEquals("export", thrown.stage());
        assertTrue(thrown.getMessage().contains("content type"), "message was: " + thrown.getMessage());
    }

    private static JsonNode pauseSequence() {
        try {
            return MAPPER.readTree("[{\"content\":{\"content\":\"pause\",\"duration\":1}}]");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
