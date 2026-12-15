package org.petergriffin.backend.reel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.petergriffin.backend.dialogue.DialogueService;
import org.petergriffin.backend.dialogue.DialogueServiceException;
import org.petergriffin.backend.prompt.Prompt;
import org.petergriffin.backend.sequence.SequenceElement;
import org.petergriffin.backend.sequence.WordSeqence;
import org.petergriffin.backend.sequence.WordSequenceElement;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class ReelService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Full reel media duration floor (voice clips plus pauses), in seconds. */
    public static final double MIN_REEL_DURATION_SECONDS = 60.0;

    /** Remainders smaller than this are not worth a filler pause. */
    private static final double MIN_FILLER_PAUSE_SECONDS = 0.01;

    /**
     * Labels recognised as a speaker prefix. PETER, STEWIE and LOIS are the
     * prompt contract; the other Family Guy names are tolerated by uppercasing.
     */
    private static final Set<String> KNOWN_SPEAKERS = Set.of(
            "PETER", "STEWIE", "LOIS", "BRIAN", "CHRIS", "MEG", "QUAGMIRE", "CLEVELAND");

    /** Full-name speaker labels mapped to their canonical name (matched uppercased). */
    private static final Map<String, String> SPEAKER_ALIASES = Map.of(
            "PETER GRIFFIN", "PETER",
            "STEWIE GRIFFIN", "STEWIE",
            "LOIS GRIFFIN", "LOIS",
            "BRIAN GRIFFIN", "BRIAN",
            "CHRIS GRIFFIN", "CHRIS",
            "MEG GRIFFIN", "MEG",
            "CLEVELAND BROWN", "CLEVELAND",
            "GLENN QUAGMIRE", "QUAGMIRE");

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
            List<SegmentSlot> slots = buildSlots(dialogueResult);
            List<String> speechLines = new ArrayList<>();
            for (SegmentSlot slot : slots) {
                if (!slot.isPause()) {
                    speechLines.add(slot.text());
                }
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
            double totalDuration = 0;
            for (SegmentSlot slot : slots) {
                if (slot.isPause()) {
                    Pause pause = new Pause();
                    video.addPauseToSequence(pause);
                    totalDuration += pause.getDuration();
                    continue;
                }
                VoiceClip clip = clips.get(clipIndex);
                Path audioFile = clipArtifacts.get(clipIndex);
                clipIndex++;

                try {
                    video.addAudioToSequence(
                            new Voice(audioFile, slot.text(), clip.getWordSeqence(), slot.speaker()));
                } catch (IOException e) {
                    //An audio read failure is a voice-stage failure: 502 stage "voice".
                    throw new VoiceServiceException(
                            "voice artifact " + audioFile + " could not be read: " + e.getMessage(), e);
                }
                totalDuration += clipDuration(clip);
            }
            if (!video.getSequence().getSequenceElements().isEmpty()) {
                float filler = fillerPauseDuration(totalDuration);
                if (filler > 0f) {
                    video.addPauseToSequence(filler);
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

            List<SegmentSlot> slots = buildSlots(dialogueResult);
            List<String> speechLines = new ArrayList<>();
            for (SegmentSlot slot : slots) {
                if (!slot.isPause()) {
                    speechLines.add(slot.text());
                }
            }

            int[] cursor = {0};
            int[] speechEmitted = {0};
            double[] totalDuration = {0};
            while (cursor[0] < slots.size() && slots.get(cursor[0]).isPause()) {
                writePauseSegment(out, cursor[0], totalDuration);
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
                        voice = new Voice(audioFile, slot.text(), clip.getWordSeqence(), slot.speaker());
                    } catch (IOException e) {
                        //An audio read failure is a voice-stage failure: 502 stage "voice".
                        throw new VoiceServiceException(
                                "voice artifact " + audioFile + " could not be read: " + e.getMessage(), e);
                    }
                    writeSegment(out, cursor[0], voice);
                    totalDuration[0] += clipDuration(clip);
                    cursor[0]++;
                    speechEmitted[0]++;
                    //Pauses are known from the dialogues, so emit them as soon as reached.
                    while (cursor[0] < slots.size() && slots.get(cursor[0]).isPause()) {
                        writePauseSegment(out, cursor[0], totalDuration);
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
                writePauseSegment(out, cursor[0], totalDuration);
                cursor[0]++;
            }
            if (cursor[0] > 0) {
                float filler = fillerPauseDuration(totalDuration[0]);
                if (filler > 0f) {
                    writeSegment(out, cursor[0], pauseWithDuration(filler));
                    cursor[0]++;
                }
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

    private void writePauseSegment(OutputStream out, int index, double[] totalDuration) throws IOException {
        Pause pause = new Pause();
        writeSegment(out, index, pause);
        totalDuration[0] += pause.getDuration();
    }

    private static Pause pauseWithDuration(float duration) {
        Pause pause = new Pause();
        pause.setDuration(duration);
        return pause;
    }

    /**
     * Clip length in seconds: the TTS-reported duration when present, otherwise
     * the end of the last word timing, or 0 when neither is available.
     */
    private static double clipDuration(VoiceClip clip) {
        if (clip.getDuration() > 0f) {
            return clip.getDuration();
        }
        WordSeqence wordSeqence = clip.getWordSeqence();
        if (wordSeqence == null) {
            return 0;
        }
        double end = 0;
        for (WordSequenceElement word : wordSeqence.getWordSequenceElements()) {
            if (word.getEnd() > end) {
                end = word.getEnd();
            }
        }
        return end;
    }

    /**
     * Remaining time to reach the floor as a 2-decimal pause, or 0 if none is
     * needed. Ceiling rounding guarantees the padded total is never short of
     * the 60s floor.
     */
    private static float fillerPauseDuration(double totalDuration) {
        //Round the shortfall to microseconds first so float clip durations
        //(e.g. 0.9f as 0.89999997) do not push an exact 49.1 to 49.11 or turn
        //an exact 0.01 shortfall into a skipped 0.009999999.
        double remaining = MIN_REEL_DURATION_SECONDS - totalDuration;
        remaining = Math.round(remaining * 1_000_000.0) / 1_000_000.0;
        if (remaining < MIN_FILLER_PAUSE_SECONDS) {
            return 0f;
        }
        double rounded = Math.ceil(remaining * 100.0) / 100.0;
        return rounded < MIN_FILLER_PAUSE_SECONDS ? 0f : (float) rounded;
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

    /**
     * Builds the ordered sequence slots shared by the non-streaming and
     * streaming paths. Blank and empty-text lines are skipped. A "*" line is
     * kept as a pause only when the most recent spoken line directly asks the
     * audience a question (its parsed text contains '?'); pauses after
     * statements and pauses with no preceding spoken line are dropped. At most
     * one pause is kept per question, so consecutive pause lines collapse.
     */
    private static List<SegmentSlot> buildSlots(List<String> dialogueResult) {
        List<SegmentSlot> slots = new ArrayList<>();
        String lastSpokenText = null;
        boolean pauseAfterCurrentSpoken = false;
        for (String line : dialogueResult) {
            if (line == null || line.isBlank()) {
                continue;
            }
            if (line.contains("*")) {
                if (lastSpokenText != null && lastSpokenText.contains("?") && !pauseAfterCurrentSpoken) {
                    slots.add(new SegmentSlot(true, null, null));
                    pauseAfterCurrentSpoken = true;
                }
                continue;
            }
            ParsedLine parsed = parseDialogueLine(line);
            if (parsed.text().isEmpty()) {
                continue;
            }
            slots.add(new SegmentSlot(false, parsed.speaker(), parsed.text()));
            lastSpokenText = parsed.text();
            pauseAfterCurrentSpoken = false;
        }
        return slots;
    }

    private record SegmentSlot(boolean pause, String speaker, String text) {
        boolean isPause() {
            return pause;
        }
    }

    /**
     * Splits an optional "SPEAKER: text" prefix off a dialogue line. The label
     * is matched case-insensitively (canonical names and full-name aliases) and
     * stripped so TTS never reads it; an unrecognised prefix is kept in the
     * text, and a missing or unrecognised label defaults the speaker to PETER.
     */
    private static ParsedLine parseDialogueLine(String line) {
        String trimmed = line.trim();
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            String label = trimmed.substring(0, colon).trim().toUpperCase(Locale.ROOT);
            String speaker = KNOWN_SPEAKERS.contains(label)
                    ? label
                    : SPEAKER_ALIASES.get(label);
            if (speaker != null) {
                return new ParsedLine(speaker, trimmed.substring(colon + 1).trim());
            }
        }
        return new ParsedLine(Voice.DEFAULT_SPEAKER, trimmed);
    }

    private record ParsedLine(String speaker, String text) {
    }

    private Path storageRoot() {
        return Paths.get(voiceStoragePath).toAbsolutePath().normalize();
    }

}
