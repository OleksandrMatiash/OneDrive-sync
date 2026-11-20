package com.onedrivesync;

/** Receives progress and diagnostics from the core, which never prints anything itself. */
public interface ProgressListener {

    void info(String message);

    void warn(String message);

    ProgressListener NONE = new ProgressListener() {
        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }
    };
}
