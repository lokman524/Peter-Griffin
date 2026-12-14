package org.petergriffin.backend.voice;

import org.petergriffin.backend.sequence.WordSeqence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class Voice {

    private final String transcription;
    private final WordSeqence wordSeqence;
    private final byte[] audioData;
    /**
     * Word Sequence will be in the following format:
     * [{
     *     content: word to be transcribed,
     *     start: local start time
     *     end: local end time
     * }]
     */

    /**
     * Reads one already-synthesized clip. The word timings come from the TTS
     * service; the audio file is owned (and deleted) by the caller, not by this
     * class.
     */
    public Voice(Path audioFile, String transcription, WordSeqence wordSeqence) throws IOException {
        this.transcription = transcription;
        this.wordSeqence = wordSeqence;
        this.audioData = Files.readAllBytes(audioFile);
    }

    public String getTranscription() {
        return transcription;
    }

    public WordSeqence getWordSeqence() {
        return wordSeqence;
    }

    public byte[] getAudioData() {
        return audioData;
    }

}
