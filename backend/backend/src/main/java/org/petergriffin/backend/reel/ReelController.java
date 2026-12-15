package org.petergriffin.backend.reel;

import org.petergriffin.backend.dialogue.DialogueServiceException;
import org.petergriffin.backend.prompt.Prompt;
import org.petergriffin.backend.voice.VoiceServiceException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping(path = "api/v1/reel")
public class ReelController {

    private final ReelService reelService;

    @Autowired
    public ReelController(ReelService reelService) {
        this.reelService = reelService;
    }

    /**
     *
     * @param prompt
     * @return 200 with the following body on success
     * {
     *     dialogues : [
     *          "Dialogue 1",
     *          "Dialogue 2",
     *          ...
     *     ],
     *     videoData :{
     *         sequence : {
     *             sequenceElements : [{
     *                 content: {
     *                  `   transcription   : "The original dialogue",
     *                      wordSequence    : {
     *                          wordSequenceElements : [{
     *                              word    : "Word to show in the subtitle",
     *                              start   : (start time)
     *                              end     : (end time)
     *                          }, ...
     *                          ]
     *                      }
     *                      audioData`      : (audio data represented in bytes)
     *                 }
     *             },{
     *                 content: {
     *                      "content" : "pause",
     *                      duration : duration of pause (should be 5)
     *                 }
     *             }]
     *         }
     *     }
     * }
     *
     * and a stage-tagged body on failure: 502 {"stage":"dialogue"|"voice","message":...},
     * 500 {"stage":"reel","message":...}. Never 200 with a null body.
     */
    @PostMapping(path = "/generate_reel")
    public ResponseEntity<Object> generateReel(@RequestBody Prompt prompt) {
        try {
            Reel reel = reelService.createReel(prompt); //Notes be received from the body of the API call
            if (reel == null) {
                return failure(HttpStatus.INTERNAL_SERVER_ERROR, "reel", "reel stage produced no reel");
            }
            return ResponseEntity.ok(reel);
        } catch (VoiceServiceException e) {
            return failure(HttpStatus.BAD_GATEWAY, "voice", e.getMessage());
        } catch (DialogueServiceException e) {
            return failure(HttpStatus.BAD_GATEWAY, "dialogue", e.getMessage());
        } catch (Exception e) {
            return failure(HttpStatus.INTERNAL_SERVER_ERROR, "reel", e.getMessage());
        }
    }

    /**
     * Streaming variant of {@link #generateReel(Prompt)}: the dialogue stage
     * still runs before headers are sent (so its failure stays a 502
     * {"stage":"dialogue"}), then the body is NDJSON events:
     * dialogues, per-segment events in sequence order, and done — or a
     * stage-tagged error event if the voice/reel stage fails mid-stream.
     */
    @PostMapping(path = "/generate_reel/stream")
    public ResponseEntity<StreamingResponseBody> generateReelStream(@RequestBody Prompt prompt) {
        // Runs before any headers are sent: a DialogueServiceException is handled
        // below as the same 502 {"stage":"dialogue"} the non-streaming path returns.
        List<String> dialogues = reelService.generateDialogues(prompt);
        if (dialogues == null) {
            throw new DialogueServiceException(
                    "dialogue stage failed: no dialogue lines were produced", null);
        }
        StreamingResponseBody body = outputStream -> reelService.streamReel(dialogues, outputStream);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson"))
                .body(body);
    }

    @ExceptionHandler(DialogueServiceException.class)
    public ResponseEntity<Object> dialogueFailure(DialogueServiceException e) {
        return failure(HttpStatus.BAD_GATEWAY, "dialogue", e.getMessage());
    }

    /** Stage-tagged 5xx body; the spec deliberately stops at status + stage. */
    private static ResponseEntity<Object> failure(HttpStatus status, String stage, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stage", stage);
        body.put("message", message == null || message.isBlank() ? stage + " stage failed" : message);
        return ResponseEntity.status(status).body(body);
    }

}
