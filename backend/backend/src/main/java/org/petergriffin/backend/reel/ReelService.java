package org.petergriffin.backend.reel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.petergriffin.backend.dialogue.DialogueService;
import org.petergriffin.backend.dialogue.DialogueServiceException;
import org.petergriffin.backend.prompt.Prompt;
import org.petergriffin.backend.sequence.SequenceElement;
import org.petergriffin.backend.video.Video;
import org.petergriffin.backend.voice.Pause;
import org.petergriffin.backend.voice.Voice;
import org.petergriffin.backend.voice.VoiceClip;
import org.petergriffin.backend.voice.VoiceService;
import org.petergriffin.backend.voice.VoiceServiceException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ReelService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DialogueService dialogueService;
    private final VoiceService voiceService;
    private final String voiceStoragePath;

    public ReelService(
            DialogueService dialogueService,
            VoiceService voiceService,
            @Value("${app.api.voice-storage-path}") String voiceStoragePath) {
        this.dialogueService = dialogueService;
        this.voiceService = voiceService;
        this.voiceStoragePath = voiceStoragePath;
    }

    /**
     * Generates the dialogue lines for a prompt. Stage-tagged so callers can
     * answer 502 {"stage":"dialogue"} when this fails before anything streams.
     */
    public List<String> generateDialogues(Prompt prompt) {
        try {
            return dialogueService.GenerateDialogues(prompt);
        } catch (Exception e) {
            //Stage-tagged so the controller can answer 502 {"stage":"dialogue"}.
            throw new DialogueServiceException("dialogue stage failed: " + e.getMessage(), e);
        }
    }

    public Reel createReel(Prompt prompt) {

        //Generates the dialogue text based on the inputed prompt (i.e. the notes) and returned at list of prompts
        List<String> dialogueResult = generateDialogues(prompt);

        Video video = new Video();
        //Every audio file this request produced; deleted in the finally block,
        //on success and on partial failure alike.
        List<Path> artifacts = new ArrayList<>();

        try {
            //A blank segment (the LLM separates lines with "/", so "a//b"
            //yields "") carries no audio; forwarding it would 400 the TTS
            //contract and fail the whole reel. A "*" line only contributes a pause.
            List<String> speechLines = new ArrayList<>();
            for (String line : dialogueResult) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                if (line.contains("*")) {
                    continue;
                }
                speechLines.add(line);
            }

            List<VoiceClip> clips = speechLines.isEmpty()
                    ? List.of()
                    : voiceService.synthesizeBatch(speechLines);

            //Resolve and register every returned artifact up front, so the
            //finally block deletes all of them on any later failure.
            List<Path> clipArtifacts = new ArrayList<>();
            VoiceServiceException firstResolveError = null;
            for (VoiceClip clip : clips) {
                try {
                    //Audio lives under VOICE_STORAGE, never in the working directory.
                    Path audioFile = voiceService.resolve(clip.getFilename());
                    if (!audioFile.startsWith(storageRoot())) {
                        throw new VoiceServiceException(
                                "voice artifact " + clip.getFilename()
                                        + " resolved outside the voice storage directory");
                    }
                    artifacts.add(audioFile);
                    clipArtifacts.add(audioFile);
                } catch (VoiceServiceException e) {
                    if (firstResolveError == null) {
                        firstResolveError = e;
                    }
                }
            }
            if (firstResolveError != null) {
                throw firstResolveError;
            }
            if (clips.size() != speechLines.size()) {
                throw new VoiceServiceException(
                        "voice batch returned " + clips.size() + " clips for " + speechLines.size() + " lines");
            }
            for (Path audioFile : clipArtifacts) {
                //A missing file is a hard failure, never a silent skip.
                if (!Files.isRegularFile(audioFile)) {
                    throw new VoiceServiceException("voice artifact missing: " + audioFile);
                }
            }

            int clipIndex = 0;
            for (String line : dialogueResult) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                if (line.contains("*")) {
                    video.addPauseToSequence();
                    continue;
                }
                VoiceClip clip = clips.get(clipIndex);
                Path audioFile = clipArtifacts.get(clipIndex);
                clipIndex++;

                try {
                    video.addAudioToSequence(new Voice(audioFile, line, clip.getWordSeqence()));
                } catch (IOException e) {
                    //An audio read failure is a voice-stage failure: 502 stage "voice".
                    throw new VoiceServiceException(
                            "voice artifact " + audioFile + " could not be read: " + e.getMessage(), e);
                }
            }
        } finally {
            for (Path artifact : artifacts) {
                voiceService.deleteArtifact(artifact);
            }
        }

        return new Reel(dialogueResult, video);
    }

    /**
     * Streams a reel as NDJSON: dialogues, then each sequence element in order
     * (pauses as soon as reached, voice segments as the TTS stream yields them),
     * then done. A failure after the first event becomes a
     * {@code {"type":"error","stage":...}} event; artifacts are deleted on every
     * path, including a client disconnect.
     */
    public void streamReel(List<String> dialogueResult, OutputStream out) throws IOException {
        List<Path> artifacts = new ArrayList<>();
        try {
            Map<String, Object> dialoguesEvent = new LinkedHashMap<>();
            dialoguesEvent.put("type", "dialogues");
            dialoguesEvent.put("dialogues", dialogueResult);
            writeEvent(out, dialoguesEvent);

            List<SegmentSlot> slots = new ArrayList<>();
            List<String> speechLines = new ArrayList<>();
            for (String line : dialogueResult) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                if (line.contains("*")) {
                    slots.add(new SegmentSlot(true, null));
                } else {
                    slots.add(new SegmentSlot(false, line));
                    speechLines.add(line);
                }
            }

            int[] cursor = {0};
            int[] speechEmitted = {0};
            while (cursor[0] < slots.size() && slots.get(cursor[0]).isPause()) {
                writeSegment(out, cursor[0], new Pause());
                cursor[0]++;
            }
            if (!speechLines.isEmpty()) {
                voiceService.synthesizeBatchStream(speechLines, (index, clip) -> {
                    if (index != speechEmitted[0]) {
                        throw new VoiceServiceException("voice stream returned index " + index
                                + " when " + speechEmitted[0] + " was expected");
                    }
                    if (cursor[0] >= slots.size() || slots.get(cursor[0]).isPause()) {
                        throw new VoiceServiceException(
                                "voice stream returned more clips than dialogue lines");
                    }
                    SegmentSlot slot = slots.get(cursor[0]);
                    Path audioFile = resolveStreamArtifact(clip, artifacts);
                    Voice voice;
                    try {
                        voice = new Voice(audioFile, slot.line(), clip.getWordSeqence());
                    } catch (IOException e) {
                        //An audio read failure is a voice-stage failure: 502 stage "voice".
                        throw new VoiceServiceException(
                                "voice artifact " + audioFile + " could not be read: " + e.getMessage(), e);
                    }
                    writeSegment(out, cursor[0], voice);
                    cursor[0]++;
                    speechEmitted[0]++;
                    //Pauses are known from the dialogues, so emit them as soon as reached.
                    while (cursor[0] < slots.size() && slots.get(cursor[0]).isPause()) {
                        writeSegment(out, cursor[0], new Pause());
                        cursor[0]++;
                    }
                });
                if (speechEmitted[0] != speechLines.size()) {
                    throw new VoiceServiceException("voice stream returned " + speechEmitted[0]
                            + " clips for " + speechLines.size() + " lines");
                }
            }
            while (cursor[0] < slots.size()) {
                if (!slots.get(cursor[0]).isPause()) {
                    throw new VoiceServiceException(
                            "voice stream did not produce sequence segment " + cursor[0]);
                }
                writeSegment(out, cursor[0], new Pause());
                cursor[0]++;
            }
            writeEvent(out, Map.of("type", "done"));
        } catch (VoiceServiceException e) {
            writeError(out, "voice", e.getMessage());
        } catch (IOException e) {
            //The client went away while we were writing; cleanup happens below.
            throw e;
        } catch (Exception e) {
            writeError(out, "reel", e.getMessage());
        } finally {
            for (Path artifact : artifacts) {
                voiceService.deleteArtifact(artifact);
            }
        }
    }

    private Path resolveStreamArtifact(VoiceClip clip, List<Path> artifacts) {
        //Audio lives under VOICE_STORAGE, never in the working directory.
        Path audioFile = voiceService.resolve(clip.getFilename());
        if (!audioFile.startsWith(storageRoot())) {
            throw new VoiceServiceException("voice artifact " + clip.getFilename()
                    + " resolved outside the voice storage directory");
        }
        artifacts.add(audioFile);
        //A missing file is a hard failure, never a silent skip.
        if (!Files.isRegularFile(audioFile)) {
            throw new VoiceServiceException("voice artifact missing: " + audioFile);
        }
        return audioFile;
    }

    private void writeSegment(OutputStream out, int index, Object content) throws IOException {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "segment");
        event.put("index", index);
        event.put("element", new SequenceElement<>(content));
        writeEvent(out, event);
    }

    private void writeError(OutputStream out, String stage, String message) throws IOException {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "error");
        event.put("stage", stage);
        event.put("message", message == null || message.isBlank() ? stage + " stage failed" : message);
        writeEvent(out, event);
    }

    private void writeEvent(OutputStream out, Map<String, Object> event) throws IOException {
        String json;
        try {
            json = MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("reel event could not be serialized: " + e.getMessage(), e);
        }
        out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private record SegmentSlot(boolean pause, String line) {
        boolean isPause() {
            return pause;
        }
    }

    private Path storageRoot() {
        return Paths.get(voiceStoragePath).toAbsolutePath().normalize();
    }

}
