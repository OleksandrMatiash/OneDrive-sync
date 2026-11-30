package com.onedrivesync.plan;

import java.util.List;

/** One step of a sync plan. Paths are decoded, '/'-separated and relative to the sync root. */
public sealed interface Action {

    enum Type { MOVE, RETIME, UPLOAD, UPDATE, DELETE }

    /** The path this action is about (the source path for a move). */
    String path();

    Type type();

    record Upload(String path, long size, String stamp) implements Action {
        @Override
        public Type type() {
            return Type.UPLOAD;
        }
    }

    record Update(String path, long size, String oldStamp, String newStamp) implements Action {
        @Override
        public Type type() {
            return Type.UPDATE;
        }
    }

    /**
     * The content is the same (equal hash) but the file's modified time differs: only the remote name
     * gets the new timestamp, nothing is uploaded. Planned only with content hashes enabled.
     */
    record Retime(String path, long size, String oldStamp, String newStamp) implements Action {
        @Override
        public Type type() {
            return Type.RETIME;
        }
    }

    /** Moves/renames a remote file; {@code path} is the old location. */
    record Move(String path, String to, long size, String stamp) implements Action {
        @Override
        public Type type() {
            return Type.MOVE;
        }
    }

    record Delete(String path, long size) implements Action {
        @Override
        public Type type() {
            return Type.DELETE;
        }
    }

    /** Deletes a whole remote folder; {@code files} lists what is inside, for information. */
    record DeleteFolder(String path, long totalSize, List<String> files) implements Action {
        @Override
        public Type type() {
            return Type.DELETE;
        }
    }
}
