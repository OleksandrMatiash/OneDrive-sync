package com.onedrivesync.cli;

import com.onedrivesync.CancellationToken;
import com.onedrivesync.ProgressListener;
import com.onedrivesync.RestoreService;
import com.onedrivesync.SyncService;
import com.onedrivesync.WrongPassphraseException;
import com.onedrivesync.crypto.KeyFile;
import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.ParsedPlan;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.plan.PlanOptions;
import com.onedrivesync.plan.SyncPlan;
import com.onedrivesync.remote.Auth;
import com.onedrivesync.remote.GraphClient;
import com.onedrivesync.remote.GraphStore;
import com.onedrivesync.remote.LocalFolderStore;
import com.onedrivesync.remote.RemoteStore;

import java.awt.Desktop;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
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
    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar plan d:\_OneDrive_ test
    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar apply OneDriveSync-plan-2026-11-20_17-29-03.txt
    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar restore test D:\Restored
    private static final String USAGE = """
            Usage:
              OneDriveSync init
              OneDriveSync plan <localPath> <oneDrivePath> [--out plan.txt] [--exclude glob]...
                                [--no-delete] [--only upload,update,move,retime,delete] [--hash]
              OneDriveSync apply [<plan.txt>] [--threads N]   (asks for the plan file if omitted)
              OneDriveSync restore <oneDrivePath> <localPath> [--threads N]
              OneDriveSync verify ...   (not implemented yet)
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
                    return apply(settings, List.of(args).subList(1, args.length), out, err);
                case "restore":
                    return restore(settings, List.of(args).subList(1, args.length), out, err);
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
        boolean hash = false;
        Set<Action.Type> only = null;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--out" -> outFile = value(args, ++i, a);
                case "--exclude" -> excludes.add(value(args, ++i, a));
                case "--no-delete" -> noDelete = true;
                case "--hash" -> hash = true;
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

        RemoteStore store = openStore(settings, localRemote, err);
        if (store == null) {
            return 1;
        }
        ProgressListener listener = listener(out, err);

        KeyFile key = new KeyFile(keyPath);
        SyncService service = new SyncService(key, store, keyPath, SyncService.DEFAULT_KDF_ITERATIONS);
        SyncPlan plan = service.plan(localRoot, remotePath, new PlanOptions(excludes, noDelete, only, hash), listener);

        Path file = Path.of(outFile != null ? outFile : PlanFile.defaultFileName(plan));
        PlanFile.write(plan, file);

        out.println();
        for (String w : plan.warnings()) {
            err.println("WARNING: " + w);
        }
        out.printf("Plan: %d move, %d retime, %d upload, %d update, %d delete%n",
                plan.count(Action.Type.MOVE), plan.count(Action.Type.RETIME), plan.count(Action.Type.UPLOAD),
                plan.count(Action.Type.UPDATE), plan.count(Action.Type.DELETE));
        out.println("Plan written to " + file.toAbsolutePath());
        if (!plan.isEmpty()) {
            out.println("Review it (delete a line or put # in front of it to skip it), then run apply.");
        }
        return 0;
    }

    /** The OneDrive store, or a local folder when {@code localRemote} is given (testing). Null after an error. */
    private static RemoteStore openStore(AppSettings settings, String localRemote, PrintStream err) {
        if (localRemote != null) {
            return new LocalFolderStore(Path.of(localRemote));
        }
        String clientId = settings.clientId();
        if (clientId == null) {
            err.println("Error: clientId is not set. Fill it in " + settings.propertiesPath()
                    + " or set ONEDRIVESYNC_CLIENT_ID.");
            return null;
        }
        Auth auth = new Auth(clientId, settings.clientSecret(), settings.tenantId(), settings.redirectUri(),
                Main::showLogin);
        return new GraphStore(new GraphClient(auth::accessToken));
    }

    private static ProgressListener listener(PrintStream out, PrintStream err) {
        return new ProgressListener() {
            @Override
            public void info(String message) {
                out.println(message);
            }

            @Override
            public void warn(String message) {
                err.println("Warning: " + message);
            }
        };
    }

    private static int apply(AppSettings settings, List<String> args, PrintStream out, PrintStream err)
            throws IOException {
        List<String> positional = new ArrayList<>();
        String localRemote = null;
        int threads = 4;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--threads" -> threads = parseThreads(value(args, ++i, a));
                case "--local-remote" -> localRemote = value(args, ++i, a); // testing: a folder plays OneDrive
                default -> {
                    if (a.startsWith("--")) {
                        throw new UsageException("Unknown option " + a);
                    }
                    positional.add(a);
                }
            }
        }
        if (positional.size() > 1) {
            throw new UsageException("apply takes at most one plan file");
        }
        Path keyPath = settings.keyPath();
        if (!Files.isRegularFile(keyPath)) {
            err.println("Error: key file not found: " + keyPath + ". Run 'init' first.");
            return 1;
        }
        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String planPath;
        if (positional.isEmpty()) {
            String newest = newestPlanFile();
            out.print("Plan file" + (newest != null ? " [" + newest + "]" : "") + ": ");
            out.flush();
            String line = stdin.readLine();
            planPath = unquote(line == null ? "" : line.trim());
            if (planPath.isEmpty()) {
                planPath = newest;
            }
            if (planPath == null) {
                err.println("Error: no plan file given.");
                return 1;
            }
        } else {
            planPath = positional.get(0);
        }
        ParsedPlan plan = PlanFile.read(Path.of(planPath));
        RemoteStore store = openStore(settings, localRemote, err);
        if (store == null) {
            return 1;
        }
        ProgressListener listener = listener(out, err);
        SyncService service = new SyncService(new KeyFile(keyPath), store, keyPath, SyncService.DEFAULT_KDF_ITERATIONS);

        SyncService.ApplyPreview preview = service.prepareApply(plan, listener);

        out.println();
        for (String s : preview.skipped()) {
            out.println("Skipped - " + s);
        }
        if (preview.notInPlan() > 0) {
            out.println(preview.notInPlan() + " change(s) are not in the plan file (new changes, or lines you removed)."
                    + " Run plan again to see them.");
        }
        List<Action> toRun = preview.toRun();
        if (toRun.isEmpty()) {
            out.println("Nothing to do.");
            return 0;
        }
        out.printf("Will run: %d move, %d retime, %d upload, %d update, %d delete%n", count(toRun, Action.Type.MOVE),
                count(toRun, Action.Type.RETIME), count(toRun, Action.Type.UPLOAD), count(toRun, Action.Type.UPDATE),
                count(toRun, Action.Type.DELETE));
        out.print("Apply these changes to OneDrive [" + plan.remotePath() + "]? [y/N] ");
        out.flush();
        String answer = stdin.readLine();
        if (answer == null || !(answer.trim().equalsIgnoreCase("y") || answer.trim().equalsIgnoreCase("yes"))) {
            out.println("Cancelled. Nothing was changed.");
            return 0;
        }

        CancellationToken token = new CancellationToken();
        Runtime.getRuntime().addShutdownHook(new Thread(token::cancel));
        ExecutionResult result = service.execute(preview, threads, listener, token);

        out.println();
        out.printf("Done: %d completed, %d skipped, %d failed, %s uploaded%n", result.done(), result.skipped(),
                result.failures().size(), PlanFile.humanSize(result.bytesUploaded()));
        for (String f : result.failures()) {
            err.println("FAILED " + f);
        }
        if (result.cancelled()) {
            out.println("The run was cancelled; run plan and apply again to finish.");
        } else if (!result.success()) {
            out.println("Some actions failed. Run plan and apply again to retry them.");
        }
        return result.success() ? 0 : 1;
    }

    private static int restore(AppSettings settings, List<String> args, PrintStream out, PrintStream err)
            throws IOException {
        List<String> positional = new ArrayList<>();
        String localRemote = null;
        int threads = 4;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--threads" -> threads = parseThreads(value(args, ++i, a));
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
            throw new UsageException("restore needs <oneDrivePath> and <localPath>");
        }
        Path keyPath = settings.keyPath();
        if (!Files.isRegularFile(keyPath)) {
            err.println("Error: key file not found: " + keyPath + ". Run 'init' first.");
            return 1;
        }
        RemoteStore store = openStore(settings, localRemote, err);
        if (store == null) {
            return 1;
        }
        ProgressListener listener = listener(out, err);
        CancellationToken token = new CancellationToken();
        Runtime.getRuntime().addShutdownHook(new Thread(token::cancel));
        ExecutionResult result = new RestoreService(new KeyFile(keyPath), store)
                .restore(positional.get(0), Path.of(positional.get(1)), threads, listener, token);

        out.println();
        out.printf("Done: %d restored, %d skipped, %d failed, %s written%n", result.done(), result.skipped(),
                result.failures().size(), PlanFile.humanSize(result.bytesUploaded()));
        for (String f : result.failures()) {
            err.println("FAILED " + f);
        }
        if (result.cancelled()) {
            out.println("The run was cancelled; run restore again to continue (finished files are skipped).");
        } else if (!result.success()) {
            out.println("Some files failed. Run restore again to retry them.");
        }
        return result.success() ? 0 : 1;
    }

    private static int parseThreads(String v) {
        int threads;
        try {
            threads = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new UsageException("--threads needs a number");
        }
        if (threads < 1 || threads > 16) {
            throw new UsageException("--threads must be between 1 and 16");
        }
        return threads;
    }

    /** The most recent {@code OneDriveSync-plan-*.txt} in the current folder (names sort by date), or null. */
    private static String newestPlanFile() {
        String newest = null;
        try (var files = Files.newDirectoryStream(Path.of("").toAbsolutePath(), "OneDriveSync-plan-*.txt")) {
            for (Path p : files) {
                String name = p.getFileName().toString();
                if (newest == null || name.compareTo(newest) > 0) {
                    newest = name;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return newest;
    }

    /** Removes the quotes that Windows adds when a file is dragged into a terminal. */
    private static String unquote(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static long count(List<Action> actions, Action.Type type) {
        return actions.stream().filter(a -> a.type() == type).count();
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
