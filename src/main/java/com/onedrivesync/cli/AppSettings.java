package com.onedrivesync.cli;

import java.io.IOException;
import java.io.Reader;
import java.net.URISyntaxException;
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
            # Directory (tenant) id, or "organizations" to sign in with any work account.
            tenantId=organizations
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

    String tenantId() {
        return setting("ONEDRIVESYNC_TENANT_ID", "tenantId", "organizations");
    }

    private String setting(String env, String key, String fallback) {
        String v = System.getenv(env);
        if (v == null || v.isBlank()) {
            v = props.getProperty(key);
        }
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    /** {@code ONEDRIVESYNC_HOME}, else the folder of the jar, else the current folder. */
    private static Path findAppDir() {
        String home = System.getenv("ONEDRIVESYNC_HOME");
        if (home != null && !home.isBlank()) {
            return Path.of(home).toAbsolutePath().normalize();
        }
        try {
            Path loc = Path.of(AppSettings.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isRegularFile(loc) && loc.getParent() != null) {
                return loc.getParent().toAbsolutePath().normalize();
            }
        } catch (URISyntaxException | RuntimeException e) {
            // fall through to the current folder
        }
        return Path.of("").toAbsolutePath().normalize();
    }
}
