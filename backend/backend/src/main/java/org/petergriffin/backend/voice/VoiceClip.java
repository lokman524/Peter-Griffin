package org.petergriffin.backend.voice;

import org.petergriffin.backend.sequence.WordSeqence;

/**
 * A single synthesized line: the storage-relative audio file name plus the
 * word timings that belong to that clip.
 *
 * The file name is relative on purpose; callers resolve it against the
 * configured VOICE_STORAGE directory instead of the process working directory.
 */
public class VoiceClip {

    private final String filename;
    private final WordSeqence wordSeqence;
    private final float duration;

    public VoiceClip(String filename, WordSeqence wordSeqence) {
        this(filename, wordSeqence, 0f);
    }

    public VoiceClip(String filename, WordSeqence wordSeqence, float duration) {
        this.filename = filename;
        this.wordSeqence = wordSeqence;
        this.duration = duration;
    }

    public String getFilename() {
        return filename;
    }

    public WordSeqence getWordSeqence() {
        return wordSeqence;
    }

    /** Clip length in seconds as reported by the TTS service; 0 when unknown. */
    public float getDuration() {
        return duration;
    }
}
