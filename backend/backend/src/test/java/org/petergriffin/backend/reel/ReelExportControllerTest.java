package org.petergriffin.backend.reel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Network-free controller tests for the MP4 export endpoint: mocked service,
 * standalone MockMvc, no Spring context, no TTS call.
 */
class ReelExportControllerTest {

    private static final String MINIMAL_BODY =
            "{\"reel\":{\"videoData\":{\"sequence\":{\"sequenceElements\":"
                    + "[{\"content\":{\"content\":\"pause\",\"duration\":1}}]}}}}";

    private static final byte[] MP4 = new byte[] {0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p'};

    private ReelExportService reelExportService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        reelExportService = mock(ReelExportService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ReelExportController(reelExportService)).build();
    }

    @Test
    void exportSuccessReturnsMp4BytesAndHeaders() throws Exception {
        when(reelExportService.exportReel(any())).thenReturn(MP4);
        String body = "{\"reel\":{\"videoData\":{\"sequence\":{\"sequenceElements\":"
                + "[{\"content\":{\"transcription\":\"hi\",\"speaker\":\"PETER\","
                + "\"audioData\":\"AAA\"}}]}}},"
                + "\"background\":\"minecraft\",\"speed\":1.0,\"preservePitch\":false}";

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("video/mp4"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"family-guy-reel.mp4\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().bytes(MP4));

        ArgumentCaptor<ReelExportRequest> captor = ArgumentCaptor.forClass(ReelExportRequest.class);
        verify(reelExportService).exportReel(captor.capture());
        ReelExportRequest request = captor.getValue();
        assertEquals("minecraft", request.background());
        assertEquals(1.0, request.speed(), 0.0001);
        assertEquals(false, request.preservePitch());
        assertTrue(request.sequence().isArray());
        assertEquals("hi", request.sequence().get(0).path("content").path("transcription").asText());
    }

    @Test
    void exportDefaultsSpeedPitchAndBackground() throws Exception {
        when(reelExportService.exportReel(any())).thenReturn(MP4);

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MINIMAL_BODY))
                .andExpect(status().isOk());

        ArgumentCaptor<ReelExportRequest> captor = ArgumentCaptor.forClass(ReelExportRequest.class);
        verify(reelExportService).exportReel(captor.capture());
        assertEquals("default", captor.getValue().background());
        assertEquals(1.5, captor.getValue().speed(), 0.0001);
        assertEquals(true, captor.getValue().preservePitch());
    }

    @Test
    void exportFailureReturns502WithExportStage() throws Exception {
        when(reelExportService.exportReel(any())).thenThrow(new ReelExportException(
                "export renderer http://voice.test/render_reel returned HTTP 500: render failed: boom"));

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MINIMAL_BODY))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.stage").value("export"))
                .andExpect(jsonPath("$.message").value(containsString("render failed: boom")));
    }

    @Test
    void renderer4xxFailureMapsTo400InsteadOf502() throws Exception {
        when(reelExportService.exportReel(any())).thenThrow(new ReelExportException(
                "export renderer http://voice.test/render_reel returned HTTP 400: bad audio",
                org.springframework.http.HttpStatus.BAD_REQUEST));

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MINIMAL_BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"))
                .andExpect(jsonPath("$.message").value(containsString("bad audio")));
    }

    @Test
    void renderer413FailureMapsTo413() throws Exception {
        when(reelExportService.exportReel(any())).thenThrow(new ReelExportException(
                "export renderer http://voice.test/render_reel returned HTTP 413: too large",
                org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE));

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MINIMAL_BODY))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.stage").value("export"))
                .andExpect(jsonPath("$.message").value(containsString("too large")));
    }

    @Test
    void malformedNestedElementsAreRejectedWith400() throws Exception {
        String[] badElements = {
                "[{\"content\":\"not-an-object\"}]",
                "[{\"content\":{\"duration\":-1}}]",
                "[{\"content\":{\"audioData\":\"\"}}]",
                "[{\"content\":{\"audioData\":\"AAA\",\"wordSeqence\":"
                        + "{\"wordSequenceElements\":[{\"word\":42,\"start\":0,\"end\":1}]}}}]",
        };
        for (String elements : badElements) {
            String body = "{\"reel\":{\"videoData\":{\"sequence\":{\"sequenceElements\":"
                    + elements + "}}}}";
            mockMvc.perform(post("/api/v1/reel/export")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.stage").value("export"));
        }
        verify(reelExportService, never()).exportReel(any());
    }

    @Test
    void missingReelIsRejectedWith400() throws Exception {
        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"))
                .andExpect(jsonPath("$.message").value(containsString("reel")));
        verify(reelExportService, never()).exportReel(any());
    }

    @Test
    void emptySequenceIsRejectedWith400() throws Exception {
        String body = "{\"reel\":{\"videoData\":{\"sequence\":{\"sequenceElements\":[]}}}}";

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"))
                .andExpect(jsonPath("$.message").value(containsString("sequenceElements")));
        verify(reelExportService, never()).exportReel(any());
    }

    @Test
    void invalidBackgroundIsRejectedWith400() throws Exception {
        String body = "{\"reel\":{\"videoData\":{\"sequence\":{\"sequenceElements\":"
                + "[{\"content\":{\"content\":\"pause\",\"duration\":1}}]}}},"
                + "\"background\":\"../etc/passwd\"}";

        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"))
                .andExpect(jsonPath("$.message").value(containsString("background")));
        verify(reelExportService, never()).exportReel(any());
    }

    @Test
    void invalidSpeedAndPitchAreRejectedWith400() throws Exception {
        String fast = MINIMAL_BODY.replaceFirst("\\}$", ",\"speed\":5}");
        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fast))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"));

        String badPitch = MINIMAL_BODY.replaceFirst("\\}$", ",\"preservePitch\":\"yes\"}");
        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badPitch))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"));
        verify(reelExportService, never()).exportReel(any());
    }

    @Test
    void missingBodyIsRejectedWith400() throws Exception {
        mockMvc.perform(post("/api/v1/reel/export")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.stage").value("export"));
        verify(reelExportService, never()).exportReel(any());
    }
}
