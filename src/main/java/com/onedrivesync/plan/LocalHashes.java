package com.onedrivesync.plan;

import com.onedrivesync.model.Entries.FileEntry;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Computes the content hashes of local files on demand, so the differ reads only the files it must. */
@FunctionalInterface
public interface LocalHashes {

    /** @return the hash of each file, by lower-cased path */
    Map<String, String> hash(List<FileEntry> files) throws IOException;
}
