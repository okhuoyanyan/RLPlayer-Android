package org.rlplayer.android;

import android.os.Process;

/** Temporarily requests Android's audio priority for an owned playback thread. */
final class AudioWorkerPriority implements AutoCloseable {
    private final int threadId;
    private final int original;
    private final boolean changed;

    AudioWorkerPriority(boolean requested) {
        threadId = Process.myTid();
        original = requested ? Process.getThreadPriority(threadId) : 0;
        boolean applied = false;
        if (requested && original > Process.THREAD_PRIORITY_AUDIO) {
            try {
                Process.setThreadPriority(threadId, Process.THREAD_PRIORITY_AUDIO);
                applied = true;
            } catch (SecurityException | IllegalArgumentException restricted) {
                android.util.Log.d("RLPlayer", "Audio worker kept its original thread priority");
            }
        }
        changed = applied;
    }

    @Override public void close() {
        if (changed) Process.setThreadPriority(threadId, original);
    }
}
