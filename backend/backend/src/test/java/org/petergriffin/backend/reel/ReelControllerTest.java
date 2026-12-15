package org.petergriffin.backend.reel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.petergriffin.backend.dialogue.DialogueServiceException;
import org.petergriffin.backend.video.Video;
import org.petergriffin.backend.voice.VoiceServiceException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Network-free controller test: MockMvc standalone, a mocked ReelService, no
 * Spring context, no TTS call. Pins the "never 200 with null" contract (AC 7).
 */
class ReelControllerTest {

    private static final String BODY = "{\"promptContent\":\"hi\"}";

    private ReelService reelService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        reelService = mock(ReelService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ReelController(reelService)).build();
    }

    @Test
    void successReturns200WithDialogues() throws Exception {
        when(reelService.createReel(any())).thenReturn(new Reel(List.of("hi"), new Video()));

        mockMvc.perform(post("/api/v1/reel/generate_reel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialogues[0]").value("hi"))
                .andExpect(jsonPath("$.videoData.sequence").exists());
    }

    @Test
    void voiceFailureReturns502WithVoiceStage() throws Exception {
        when(reelService.createReel(any())).thenThrow(new VoiceServiceException(
                "voice TTS request to http://voice.test/synthesize failed: Read timed out"));

        mockMvc.perform(post("/api/v1/reel/generate_reel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.stage").value("voice"))
                .andExpect(jsonPath("$.message").value(containsString("Read timed out")));
    }

    @Test
    void dialogueFailureReturns502WithDialogueStage() throws Exception {
        when(reelService.createReel(any())).thenThrow(new DialogueServiceException(
                "dialogue stage failed: no lines", new IllegalStateException("no lines")));

        mockMvc.perform(post("/api/v1/reel/generate_reel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.stage").value("dialogue"))
                .andExpect(jsonPath("$.message").value(containsString("no lines")));
    }

    @Test
    void streamSuccessReturnsNdjsonEvents() throws Exception {
        when(reelService.generateDialogues(any())).thenReturn(List.of("hi"));
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(1);
            out.write(("{\"type\":\"dialogues\",\"dialogues\":[\"hi\"]}\n"
                    + "{\"type\":\"done\"}\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return null;
        }).when(reelService).streamReel(anyList(), any());

        MvcResult started = mockMvc.perform(post("/api/v1/reel/generate_reel/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/x-ndjson"))
                .andExpect(content().string(containsString("\"type\":\"dialogues\"")))
                .andExpect(content().string(containsString("\"type\":\"done\"")));
    }

    @Test
    void streamDialogueFailureReturns502BeforeStreaming() throws Exception {
        when(reelService.generateDialogues(any())).thenThrow(new DialogueServiceException(
                "dialogue stage failed: no lines", new IllegalStateException("no lines")));

        mockMvc.perform(post("/api/v1/reel/generate_reel/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.stage").value("dialogue"))
                .andExpect(jsonPath("$.message").value(containsString("no lines")));
        verify(reelService, org.mockito.Mockito.never()).streamReel(anyList(), any());
    }
}
