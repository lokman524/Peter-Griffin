package org.petergriffin.backend.reel;

import org.petergriffin.backend.dialogue.DialogueService;
import org.petergriffin.backend.dialogue.DialogueServiceException;
import org.petergriffin.backend.prompt.Prompt;
import org.petergriffin.backend.video.Video;
import org.petergriffin.backend.voice.Voice;
import org.petergriffin.backend.voice.VoiceClip;
import org.petergriffin.backend.voice.VoiceService;
import org.petergriffin.backend.voice.VoiceServiceException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

@Service
public class ReelService {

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

    public Reel createReel(Prompt prompt) {

        //Generates the dialogue text based on the inputed prompt (i.e. the notes) and returned at list of prompts
        List<String> dialogueResult;
        try {
            dialogueResult = dialogueService.GenerateDialogues(prompt);
        } catch (Exception e) {
            //Stage-tagged so the controller can answer 502 {"stage":"dialogue"}.
            throw new DialogueServiceException("dialogue stage failed: " + e.getMessage(), e);
        }

        Video video = new Video();
        //Every audio file this request produced; deleted in the finally block,
        //on success and on partial failure alike.
        List<Path> artifacts = new ArrayList<>();

        try {
            for (String line : dialogueResult) {
                //A blank segment (the LLM separates lines with "/", so "a//b"
                //yields "") carries no audio; forwarding it would 400 the TTS
                //contract and fail the whole reel.
                if (line == null || line.isBlank()) {
                    continue;
                }
                if (line.contains("*")) {
                    video.addPauseToSequence();
                    continue;
                }

                VoiceClip clip = voiceService.synthesize(line);
                //Audio lives under VOICE_STORAGE, never in the working directory.
                Path audioFile = voiceService.resolve(clip.getFilename());

                if (!audioFile.startsWith(storageRoot())) {
                    throw new VoiceServiceException(
                            "voice artifact " + clip.getFilename() + " resolved outside the voice storage directory");
                }
                //A missing file is a hard failure, never a silent skip.
                if (!Files.isRegularFile(audioFile)) {
                    throw new VoiceServiceException("voice artifact missing: " + audioFile);
                }
                //Register only a validated artifact, so the finally block can
                //never delete something outside the owned directory.
                artifacts.add(audioFile);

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

    private Path storageRoot() {
        return Paths.get(voiceStoragePath).toAbsolutePath().normalize();
    }

}
