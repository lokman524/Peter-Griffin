package org.petergriffin.backend.voice;

import org.petergriffin.backend.sequence.WordSeqence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public class Voice {

    public static final String DEFAULT_SPEAKER = "PETER";

    private final String transcription;
    private final WordSeqence wordSeqence;
    private final byte[] audioData;
    private final String speaker;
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
        this(audioFile, transcription, wordSeqence, DEFAULT_SPEAKER);
    }

    /**
     * Reads one already-synthesized clip and records which character speaks
     * the line. A missing/blank speaker defaults to PETER; the label is stored
     * uppercase so future TTS routing can switch voices by speaker.
     */
    public Voice(Path audioFile, String transcription, WordSeqence wordSeqence, String speaker)
            throws IOException {
        this.transcription = transcription;
        this.wordSeqence = wordSeqence;
        this.speaker = speaker == null || speaker.isBlank()
                ? DEFAULT_SPEAKER
                : speaker.trim().toUpperCase(Locale.ROOT);
        this.audioData = Files.readAllBytes(audioFile);
    }

    public String getTranscription() {
        return transcription;
    }

    public String getSpeaker() {
        return speaker;
    }

    public WordSeqence getWordSeqence() {
        return wordSeqence;
    }

    public byte[] getAudioData() {
        return audioData;
    }

}
