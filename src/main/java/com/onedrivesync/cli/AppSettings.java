package com.onedrivesync.cli;

import com.onedrivesync.exec.TransferOptions;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Location of the application folder and the Entra ID app registration settings. */
final class AppSettings {

    static final String PROPERTIES_NAME = "OneDriveSync.properties";

    static final String PROPERTIES_TEMPLATE = """
            # Entra ID app registration used to sign in to OneDrive for Business.
            # Register a "Mobile and desktop applications" app with redirect URI http://localhost
            # and the delegated permissions Files.ReadWrite and offline_access.
            clientId=
            # Only if the app is registered under the "Web" platform (a confidential client). Prefer the
            # "Mobile and desktop applications" platform with "Allow public client flows" and no secret.
            # clientSecret=
            # Directory (tenant) id, or "organizations" to sign in with any work account.
            tenantId=organizations
            # The OneDrive folder that holds the encrypted data (used by plan, apply and restore).
            # It cannot be overridden on the command line.
            oneDrivePath=
            # Redirect URI registered in the app registration. It must match exactly and point to
            # localhost; the app listens on its port and path while you sign in.
            # Leave it as is for "http://localhost" (any free port), or use a fixed one, for example:
            # redirectUri=http://localhost:8080/callback
            redirectUri=http://localhost
            # Open a browser on this computer for the sign-in. Set to false when you sign in on another
            # computer: copy the printed address there and paste the address it ends on back into the app.
            # openBrowser=true
            # Parallel transfers for apply and restore (1-16). Overridden by --threads.
            # threads=4
            # How many of those threads take big files first, so one huge upload never blocks the small
            # ones (0 = no separate lane). Overridden by --big-threads.
            # bigThreads=2
            # Files of at least this size (MB) are "big". Overridden by --big-threshold-mb.
            # bigThresholdMb=100
            # Folder for the log files (default: the "logs" folder next to the key file).
            # logDir=
            """;

    private final Path appDir;
    private final Properties props = new Properties();

    private AppSettings(Path appDir) {
        this.appDir = appDir;
    }

    static AppSettings load() throws IOException {
        AppSettings s = new AppSettings(findAppDir());
        Path file = s.propertiesPath();
        if (Files.isRegularFile(file)) {
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                s.props.load(r);
            }
        }
        return s;
    }

    Path appDir() {
        return appDir;
    }

    Path keyPath() {
        return appDir.resolve("OneDriveSync.key");
    }

    Path propertiesPath() {
        return appDir.resolve(PROPERTIES_NAME);
    }

    String clientId() {
        return setting("ONEDRIVESYNC_CLIENT_ID", "clientId", null);
    }

    /** Optional; only needed when the app registration uses the "Web" platform. */
    String clientSecret() {
        return setting("ONEDRIVESYNC_CLIENT_SECRET", "clientSecret", null);
    }

    /** Redirect URI of the app registration, or null for the default {@code http://localhost}. */
    String redirectUri() {
        return setting("ONEDRIVESYNC_REDIRECT_URI", "redirectUri", null);
    }

    String tenantId() {
        return setting("ONEDRIVESYNC_TENANT_ID", "tenantId", "organizations");
    }

    /** Whether to open a browser on this computer for the sign-in (default yes; the address is always printed). */
    boolean openBrowser() {
        String v = setting("ONEDRIVESYNC_OPEN_BROWSER", "openBrowser", "true");
        return !(v.equalsIgnoreCase("false") || v.equalsIgnoreCase("no") || v.equals("0"));
    }

    /**
     * The OneDrive folder that holds the encrypted data, or null if it is not set. It is read from the properties
     * file only: neither an environment variable nor a command-line option can override it, so a run can never
     * point at another folder by accident.
     */
    String oneDrivePath() {
        String v = props.getProperty("oneDrivePath");
        return v == null || v.isBlank() ? null : v.trim();
    }

    /** Parallel transfers for {@code apply} and {@code restore}; the {@code --threads} option wins. */
    int threads() {
        return intSetting("ONEDRIVESYNC_THREADS", "threads", TransferOptions.DEFAULT_THREADS, 1, 16);
    }

    /** How many of the threads take big files first (0 = no separate lane). */
    int bigThreads() {
        return intSetting("ONEDRIVESYNC_BIG_THREADS", "bigThreads", TransferOptions.DEFAULT_BIG_THREADS, 0, 16);
    }

    /** Files of at least this many MB count as big. */
    long bigThresholdMb() {
        return intSetting("ONEDRIVESYNC_BIG_THRESHOLD_MB", "bigThresholdMb",
                (int) (TransferOptions.DEFAULT_BIG_THRESHOLD_BYTES / (1024 * 1024)), 1, Integer.MAX_VALUE);
    }

    /** Folder for the log files (default: {@code logs} in the application folder). */
    Path logDir() {
        String v = setting("ONEDRIVESYNC_LOG_DIR", "logDir", null);
        return v == null ? appDir.resolve("logs") : Path.of(v).toAbsolutePath().normalize();
    }

    private int intSetting(String env, String key, int fallback, int min, int max) {
        String v = setting(env, key, null);
        if (v == null) {
            return fallback;
        }
        try {
            int n = Integer.parseInt(v);
            if (n < min || n > max) {
                throw new IllegalArgumentException(key + " must be between " + min + " and " + max + " (got " + v + ")");
            }
            return n;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a number (got " + v + ")");
        }
    }

    private String setting(String env, String key, String fallback) {
        String v = System.getenv(env);
        if (v == null || v.isBlank()) {
            v = props.getProperty(key);
        }
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    /** {@code ONEDRIVESYNC_HOME} if set, otherwise the folder the program is run from. */
    private static Path findAppDir() {
        String home = System.getenv("ONEDRIVESYNC_HOME");
        if (home != null && !home.isBlank()) {
            return Path.of(home).toAbsolutePath().normalize();
        }
        return Path.of("").toAbsolutePath().normalize();
    }
}
