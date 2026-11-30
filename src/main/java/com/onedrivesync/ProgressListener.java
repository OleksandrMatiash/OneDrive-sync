package com.onedrivesync;

import com.onedrivesync.exec.ProgressSnapshot;

/** Receives progress and diagnostics from the core, which never prints anything itself. */
public interface ProgressListener {

    void info(String message);

    void warn(String message);

    /** Detail such as one line per finished file; meant for a log file, not for the screen. */
    default void debug(String message) {
    }

    /** Called about every two seconds while transfers run, and once more when they have finished. */
    default void progress(ProgressSnapshot snapshot) {
    }

    ProgressListener NONE = new ProgressListener() {
        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }
    };
}
