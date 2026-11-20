package com.onedrivesync.local;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Glob exclusions relative to the sync root, matched case-insensitively against '/'-separated paths.
 * <ul>
 *   <li>{@code *} matches within one segment, {@code **} across segments, {@code ?} one character.</li>
 *   <li>A pattern ending in {@code /} excludes a whole folder.</li>
 *   <li>Any other pattern matches files and folders; an excluded folder excludes everything inside it.</li>
 * </ul>
 */
public final class ExcludeMatcher {

    private record Rule(String text, Pattern regex, boolean folderOnly) {
    }

    private final List<Rule> rules = new ArrayList<>();
    private final List<String> patterns;

    public ExcludeMatcher(List<String> patterns) {
        this.patterns = List.copyOf(patterns);
        for (String p : patterns) {
            String norm = p.replace('\\', '/');
            boolean folderOnly = norm.endsWith("/");
            if (folderOnly) {
                norm = norm.substring(0, norm.length() - 1);
            }
            if (norm.startsWith("/")) {
                norm = norm.substring(1);
            }
            rules.add(new Rule(p, Pattern.compile(toRegex(norm), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE),
                    folderOnly));
        }
    }

    public List<String> patterns() {
        return patterns;
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /** @param relPath relative path with '/' separators; {@code isDir} says what its last segment is */
    public boolean isExcluded(String relPath, boolean isDir) {
        if (rules.isEmpty()) {
            return false;
        }
        int end = -1;
        while (true) {
            end = relPath.indexOf('/', end + 1);
            boolean last = end < 0;
            String prefix = last ? relPath : relPath.substring(0, end);
            boolean prefixIsDir = !last || isDir;
            for (Rule r : rules) {
                if ((!r.folderOnly || prefixIsDir) && r.regex.matcher(prefix).matches()) {
                    return true;
                }
            }
            if (last) {
                return false;
            }
        }
    }

    static String toRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i += 2;
                    if (i < glob.length() && glob.charAt(i) == '/') {
                        sb.append("(?:.*/)?");
                        i++;
                    } else {
                        sb.append(".*");
                    }
                    continue;
                }
                sb.append("[^/]*");
            } else if (c == '?') {
                sb.append("[^/]");
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
            i++;
        }
        return sb.toString();
    }
}
