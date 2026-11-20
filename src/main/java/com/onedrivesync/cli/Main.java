package com.onedrivesync.cli;

import com.onedrivesync.ProgressListener;
import com.onedrivesync.SyncService;
import com.onedrivesync.WrongPassphraseException;
import com.onedrivesync.crypto.KeyFile;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.plan.PlanOptions;
import com.onedrivesync.plan.SyncPlan;
import com.onedrivesync.remote.Auth;
import com.onedrivesync.remote.GraphClient;
import com.onedrivesync.remote.GraphStore;
import com.onedrivesync.remote.LocalFolderStore;
import com.onedrivesync.remote.RemoteStore;

import java.awt.Desktop;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class Main {

    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar init
    private static final String USAGE = """
            Usage:
              OneDriveSync init
              OneDriveSync plan <localPath> <oneDrivePath> [--out plan.txt] [--exclude glob]...
                                [--no-delete] [--only upload,update,move,delete]
              OneDriveSync apply|restore|verify ...   (not implemented yet)
            """;

    private Main() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        System.exit(run(args, out, err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.print(USAGE);
            return 2;
        }
        try {
            AppSettings settings = AppSettings.load();
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "init":
                    return init(settings, out, err);
                case "plan":
                    return plan(settings, List.of(args).subList(1, args.length), out, err);
                case "apply":
                case "restore":
                case "verify":
                    err.println("The '" + args[0] + "' command is not implemented yet.");
                    return 2;
                default:
                    err.println("Unknown command: " + args[0]);
                    err.print(USAGE);
                    return 2;
            }
        } catch (UsageException e) {
            err.println("Error: " + e.getMessage());
            err.print(USAGE);
            return 2;
        } catch (WrongPassphraseException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        } catch (IOException | RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    private static int init(AppSettings settings, PrintStream out, PrintStream err) throws IOException {
        Path keyPath = settings.keyPath();
        try {
            KeyFile.create(keyPath);
        } catch (FileAlreadyExistsException e) {
            err.println("Error: " + keyPath + " already exists; refusing to overwrite it.");
            return 1;
        }
        out.println("Created key file: " + keyPath);
        out.println();
        out.println("IMPORTANT: this file is the only way to decrypt your data. Back it up somewhere other");
        out.println("than this PC, and never inside the OneDrive account. If it is lost, the data is gone.");
        Path props = settings.propertiesPath();
        if (!Files.exists(props)) {
            Files.writeString(props, AppSettings.PROPERTIES_TEMPLATE, StandardCharsets.UTF_8);
            out.println();
            out.println("Created " + props + ": fill in clientId (your Entra ID app registration) before running 'plan'.");
        }
        return 0;
    }

    private static int plan(AppSettings settings, List<String> args, PrintStream out, PrintStream err)
            throws IOException {
        List<String> positional = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        String outFile = null;
        String localRemote = null;
        boolean noDelete = false;
        Set<Action.Type> only = null;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--out" -> outFile = value(args, ++i, a);
                case "--exclude" -> excludes.add(value(args, ++i, a));
                case "--no-delete" -> noDelete = true;
                case "--only" -> only = parseOnly(value(args, ++i, a));
                case "--local-remote" -> localRemote = value(args, ++i, a); // testing: a folder plays OneDrive
                default -> {
                    if (a.startsWith("--")) {
                        throw new UsageException("Unknown option " + a);
                    }
                    positional.add(a);
                }
            }
        }
        if (positional.size() != 2) {
            throw new UsageException("plan needs <localPath> and <oneDrivePath>");
        }
        Path localRoot = Path.of(positional.get(0));
        String remotePath = positional.get(1);

        Path keyPath = settings.keyPath();
        if (!Files.isRegularFile(keyPath)) {
            err.println("Error: key file not found: " + keyPath + ". Run 'init' first.");
            return 1;
        }

        RemoteStore store;
        if (localRemote != null) {
            store = new LocalFolderStore(Path.of(localRemote));
        } else {
            String clientId = settings.clientId();
            if (clientId == null) {
                err.println("Error: clientId is not set. Fill it in " + settings.propertiesPath()
                        + " or set ONEDRIVESYNC_CLIENT_ID.");
                return 1;
            }
            Auth auth = new Auth(clientId, settings.clientSecret(), settings.tenantId(), settings.redirectUri(), Main::showLogin);
            store = new GraphStore(new GraphClient(auth::accessToken));
        }

        ProgressListener listener = new ProgressListener() {
            @Override
            public void info(String message) {
                out.println(message);
            }

            @Override
            public void warn(String message) {
                err.println("Warning: " + message);
            }
        };

        KeyFile key = new KeyFile(keyPath);
        SyncService service = new SyncService(key, store, keyPath, SyncService.DEFAULT_KDF_ITERATIONS);
        SyncPlan plan = service.plan(localRoot, remotePath, new PlanOptions(excludes, noDelete, only), listener);

        Path file = Path.of(outFile != null ? outFile : PlanFile.defaultFileName(plan));
        PlanFile.write(plan, file);

        out.println();
        for (String w : plan.warnings()) {
            err.println("WARNING: " + w);
        }
        out.printf("Plan: %d move, %d upload, %d update, %d delete%n",
                plan.count(Action.Type.MOVE), plan.count(Action.Type.UPLOAD),
                plan.count(Action.Type.UPDATE), plan.count(Action.Type.DELETE));
        out.println("Plan written to " + file.toAbsolutePath());
        if (!plan.isEmpty()) {
            out.println("Review it (delete a line or put # in front of it to skip it), then run apply.");
        }
        return 0;
    }

    private static String value(List<String> args, int index, String option) {
        if (index >= args.size()) {
            throw new UsageException(option + " needs a value");
        }
        return args.get(index);
    }

    private static Set<Action.Type> parseOnly(String text) {
        Set<Action.Type> set = EnumSet.noneOf(Action.Type.class);
        for (String part : text.split(",")) {
            try {
                set.add(Action.Type.valueOf(part.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new UsageException("Unknown action type in --only: " + part);
            }
        }
        return set;
    }

    private static void showLogin(java.net.URI url) {
        System.out.println("Opening the browser to sign in to OneDrive. If it does not open, visit:");
        System.out.println(url);
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(url);
            }
        } catch (IOException | RuntimeException e) {
            // the URL has been printed; the user can open it by hand
        }
    }

    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
