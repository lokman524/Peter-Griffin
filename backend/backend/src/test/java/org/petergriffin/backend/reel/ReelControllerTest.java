package org.petergriffin.backend.reel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.petergriffin.backend.dialogue.DialogueServiceException;
import org.petergriffin.backend.video.Video;
import org.petergriffin.backend.voice.VoiceServiceException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
}
