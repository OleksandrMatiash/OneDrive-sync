package com.onedrivesync.local;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExcludeMatcherTest {

    @Test
    void folderPatternExcludesEverythingInside() {
        ExcludeMatcher m = new ExcludeMatcher(List.of("Temp/", "Photos/2024/raw/"));
        assertTrue(m.isExcluded("temp", true));
        assertTrue(m.isExcluded("TEMP/a/b.txt", false));
        assertTrue(m.isExcluded("Photos/2024/raw/x.cr2", false));
        assertFalse(m.isExcluded("Photos/2024/jpg/x.jpg", false));
        assertFalse(m.isExcluded("temp", false)); // a file called "temp" is not a folder
        assertFalse(m.isExcluded("a/Temp/x.txt", false)); // patterns are relative to the root
    }

    @Test
    void globsMatchAtAnyDepthWithDoubleStar() {
        ExcludeMatcher m = new ExcludeMatcher(List.of("**/*.tmp", "*.log"));
        assertTrue(m.isExcluded("a.tmp", false));
        assertTrue(m.isExcluded("x/y/z.TMP", false));
        assertTrue(m.isExcluded("run.log", false));
        assertFalse(m.isExcluded("x/run.log", false));
        assertFalse(m.isExcluded("x/y/z.txt", false));
    }

    @Test
    void emptyMatcherExcludesNothing() {
        assertFalse(new ExcludeMatcher(List.of()).isExcluded("a/b", false));
    }
}
