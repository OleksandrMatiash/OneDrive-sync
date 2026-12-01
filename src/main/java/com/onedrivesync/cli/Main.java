package com.onedrivesync.cli;

import com.onedrivesync.CancellationToken;
import com.onedrivesync.ProgressListener;
import com.onedrivesync.RestoreService;
import com.onedrivesync.SyncService;
import com.onedrivesync.WrongPassphraseException;
import com.onedrivesync.crypto.KeyFile;
import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.exec.TransferOptions;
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

import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class Main {

    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar init
    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar plan d:\_OneDrive_
    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar apply OneDriveSync-plan-2026-11-20_17-29-03.txt
    // c:\PortablePrograms\jdk-17.0.2\bin\java -jar target\OneDriveSync.jar restore test D:\Restored

    // apply:  C:\PortablePrograms\jdk-17.0.2\bin\java.exe -Dfile.encoding=UTF-8 -classpath D:\OtherProjects\OneDrive-sync2\target\classes;C:\Users\OleksandrMatiash\.m2\repository\com\fasterxml\jackson\core\jackson-databind\2.20.2\jackson-databind-2.20.2.jar;C:\Users\OleksandrMatiash\.m2\repository\com\fasterxml\jackson\core\jackson-annotations\2.20\jackson-annotations-2.20.jar;C:\Users\OleksandrMatiash\.m2\repository\com\fasterxml\jackson\core\jackson-core\2.20.2\jackson-core-2.20.2.jar com.onedrivesync.cli.Main apply
    private static final String USAGE = """
            Usage:
              OneDriveSync init
              OneDriveSync plan <localPath> [--out plan.txt] [--exclude glob]...
                                [--no-delete] [--only upload,update,move,retime,delete] [--hash]
              OneDriveSync apply [<plan.txt>] [--threads N] [--big-threads B] [--big-threshold-mb M] [--verbose]
                                 (asks for the plan file if omitted)
              OneDriveSync restore <localPath> [--threads N] [--big-threads B]
                                   [--big-threshold-mb M] [--verbose]
              OneDriveSync verify ...   (not implemented yet)

            The OneDrive folder is oneDrivePath in OneDriveSync.properties; it cannot be given on the command line.

            apply and restore: Ctrl+C once stops after the running transfers finish; Ctrl+C twice aborts at once.
            Every run writes a log file to the "logs" folder (see logDir in OneDriveSync.properties).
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

    // ---- log, console, Ctrl+C ----

    /** The console + log file of one run. The log is named after the start of the process. */
    private static ConsoleProgress openConsole(AppSettings settings, String command, List<String> args,
                                               PrintStream out, PrintStream err, boolean verbose,
                                               RemoteStore store) {
        FileLog log = FileLog.open(settings.logDir(), command, LocalDateTime.now());
        if (log == null) {
            err.println("Warning: cannot create a log file in " + settings.logDir() + "; continuing without it.");
        }
        ConsoleProgress console = new ConsoleProgress(out, err, log, System.console() != null, verbose);
        console.logOnly("INFO", "OneDriveSync " + command + " " + String.join(" ", args));
        console.logOnly("INFO", "Java " + System.getProperty("java.version") + ", "
                + System.getProperty("os.name") + ", working folder " + Path.of("").toAbsolutePath());
        if (store instanceof GraphStore graph) {
            graph.setListener(console);
        }
        return console;
    }

    /** Logs an error that ends the command, then lets it propagate. */
    private static void logFailure(ConsoleProgress console, Exception e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        console.logOnly("ERROR", sw.toString().trim());
    }

    /**
     * First Ctrl+C: stop after the running transfers finish. Second: abort them at once. Third: give up
     * waiting and exit. If the signal cannot be hooked (a JDK without sun.misc.Signal), the shutdown hook
     * still aborts when the process is ended.
     */
    private static void installInterrupt(CancellationToken token, ConsoleProgress console) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            token.abort();
            console.logOnly("WARN", "Process is ending");
            console.close();
        }));
        try {
            Class<?> signalClass = Class.forName("sun.misc.Signal");
            Class<?> handlerClass = Class.forName("sun.misc.SignalHandler");
            Object handler = java.lang.reflect.Proxy.newProxyInstance(Main.class.getClassLoader(),
                    new Class<?>[] {handlerClass}, new java.lang.reflect.InvocationHandler() {
                        private int presses;

                        @Override
                        public synchronized Object invoke(Object proxy, java.lang.reflect.Method method, Object[] a) {
                            if (!method.getName().equals("handle")) {
                                return null;
                            }
                            presses++;
                            if (presses == 1) {
                                token.requestStop();
                                console.logOnly("WARN", "Stop requested (Ctrl+C): finishing the running transfers");
                            } else if (presses == 2) {
                                token.requestStop();
                                console.logOnly("WARN", "Abort requested (Ctrl+C again): interrupting transfers");
                            } else {
                                console.logOnly("WARN", "Exiting immediately (third Ctrl+C)");
                                console.close();
                                Runtime.getRuntime().halt(130);
                            }
                            return null;
                        }
                    });
            signalClass.getMethod("handle", signalClass, handlerClass)
                    .invoke(null, signalClass.getConstructor(String.class).newInstance("INT"), handler);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            console.logOnly("WARN", "Ctrl+C handling is not available: " + e);
        }
    }

    private static TransferOptions transferOptions(AppSettings settings, Integer threads, Integer bigThreads,
                                                   Long bigThresholdMb) {
        int t = threads != null ? threads : settings.threads();
        int b = bigThreads != null ? bigThreads : settings.bigThreads();
        long mb = bigThresholdMb != null ? bigThresholdMb : settings.bigThresholdMb();
        return new TransferOptions(t, b, mb * 1024 * 1024);
    }

    private static String describe(TransferOptions o) {
        return o.threads() + " threads (" + o.bigThreads() + " for files of " + (o.bigThresholdBytes() >> 20)
                + " MB or more, " + o.smallThreads() + " for the others)";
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

    /** The configured OneDrive folder, or null (after printing an error) if it is not set. */
    private static String requireOneDrivePath(AppSettings settings, PrintStream err) {
        String path = settings.oneDrivePath();
        if (path == null) {
            err.println("Error: oneDrivePath is not set. Fill it in " + settings.propertiesPath() + ".");
        }
        return path;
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
        if (positional.size() != 1) {
            throw new UsageException("plan needs <localPath> only; the OneDrive folder is oneDrivePath in "
                    + AppSettings.PROPERTIES_NAME);
        }
        Path localRoot = Path.of(positional.get(0));
        String remotePath = requireOneDrivePath(settings, err);
        if (remotePath == null) {
            return 1;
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
        ConsoleProgress listener = openConsole(settings, "plan", args, out, err, false, store);
        try {
            KeyFile key = new KeyFile(keyPath);
            SyncService service = new SyncService(key, store, keyPath, SyncService.DEFAULT_KDF_ITERATIONS);
            SyncPlan plan = service.plan(localRoot, remotePath, new PlanOptions(excludes, noDelete, only, hash),
                    listener);

            Path file = Path.of(outFile != null ? outFile : PlanFile.defaultFileName(plan));
            PlanFile.write(plan, file);

            out.println();
            for (String w : plan.warnings()) {
                err.println("WARNING: " + w);
                listener.logOnly("WARN", w);
            }
            String summary = String.format("Plan: %d move, %d retime, %d upload, %d update, %d delete",
                    plan.count(Action.Type.MOVE), plan.count(Action.Type.RETIME), plan.count(Action.Type.UPLOAD),
                    plan.count(Action.Type.UPDATE), plan.count(Action.Type.DELETE));
            out.println(summary);
            listener.logOnly("INFO", summary);
            out.println("Plan written to " + file.toAbsolutePath());
            listener.logOnly("INFO", "Plan written to " + file.toAbsolutePath());
            if (!plan.isEmpty()) {
                out.println("Review it (delete a line or put # in front of it to skip it), then run apply.");
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            logFailure(listener, e);
            throw e;
        } finally {
            finishConsole(listener, out);
        }
    }

    /** Closes the log and prints where it is. */
    private static void finishConsole(ConsoleProgress console, PrintStream out) {
        java.nio.file.Path log = console.logPath();
        console.close();
        if (log != null) {
            out.println("Log: " + log);
        }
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
                new ConsoleAuthPrompter(System.out, ConsoleInput.system(), settings.openBrowser()));
        return new GraphStore(new GraphClient(auth::accessToken));
    }

    private static int apply(AppSettings settings, List<String> args, PrintStream out, PrintStream err)
            throws IOException {
        List<String> positional = new ArrayList<>();
        String localRemote = null;
        Integer threads = null;
        Integer bigThreads = null;
        Long bigThresholdMb = null;
        boolean verbose = false;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--threads" -> threads = parseThreads(value(args, ++i, a));
                case "--big-threads" -> bigThreads = parseBigThreads(value(args, ++i, a));
                case "--big-threshold-mb" -> bigThresholdMb = parseBigThresholdMb(value(args, ++i, a));
                case "--verbose" -> verbose = true;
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
        TransferOptions options = transferOptions(settings, threads, bigThreads, bigThresholdMb);
        Path keyPath = settings.keyPath();
        if (!Files.isRegularFile(keyPath)) {
            err.println("Error: key file not found: " + keyPath + ". Run 'init' first.");
            return 1;
        }
        ConsoleInput stdin = ConsoleInput.system();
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
        String remotePath = requireOneDrivePath(settings, err);
        if (remotePath == null) {
            return 1;
        }
        if (!remotePath.equals(plan.remotePath())) {
            err.println("Error: the plan was made for OneDrive folder '" + plan.remotePath()
                    + "', but oneDrivePath in " + settings.propertiesPath() + " is '" + remotePath
                    + "'. Make a new plan.");
            return 1;
        }        RemoteStore store = openStore(settings, localRemote, err);
        if (store == null) {
            return 1;
        }
        ConsoleProgress listener = openConsole(settings, "apply", args, out, err, verbose, store);
        try {
            listener.logOnly("INFO", "Plan file " + Path.of(planPath).toAbsolutePath() + ": local " + plan.localRoot()
                    + ", remote " + plan.remotePath());
            listener.logOnly("INFO", "Transfers: " + describe(options));
            SyncService service = new SyncService(new KeyFile(keyPath), store, keyPath,
                    SyncService.DEFAULT_KDF_ITERATIONS);

            SyncService.ApplyPreview preview = service.prepareApply(plan, listener);

            out.println();
            printSkipped(preview.skipped(), out, listener);
            if (preview.notInPlan() > 0) {
                String msg = preview.notInPlan() + " change(s) are not in the plan file (new changes, or lines you "
                        + "removed). Run plan again to see them.";
                out.println(msg);
                listener.logOnly("INFO", msg);
            }
            List<Action> toRun = preview.toRun();
            if (toRun.isEmpty()) {
                out.println("Nothing to do.");
                listener.logOnly("INFO", "Nothing to do.");
                return 0;
            }
            String will = String.format("Will run: %d move, %d retime, %d upload, %d update, %d delete",
                    count(toRun, Action.Type.MOVE), count(toRun, Action.Type.RETIME), count(toRun, Action.Type.UPLOAD),
                    count(toRun, Action.Type.UPDATE), count(toRun, Action.Type.DELETE));
            out.println(will);
            listener.logOnly("INFO", will);
            out.println("Using " + describe(options) + ".");
            out.print("Apply these changes to OneDrive [" + plan.remotePath() + "]? [y/N] ");
            out.flush();
            String answer = stdin.readLine();
            if (answer == null || !(answer.trim().equalsIgnoreCase("y") || answer.trim().equalsIgnoreCase("yes"))) {
                out.println("Cancelled. Nothing was changed.");
                listener.logOnly("INFO", "Cancelled by the user. Nothing was changed.");
                return 0;
            }

            CancellationToken token = new CancellationToken();
            installInterrupt(token, listener);
            out.println("Press Ctrl+C once to stop after the running transfers, twice to abort at once.");
            if (System.console() != null) {
                out.println("(Do not click into this window: selecting text pauses the output in classic cmd.)");
            }
            long started = System.currentTimeMillis();
            ExecutionResult result = service.execute(preview, options, listener, token);
            listener.finish();

            out.println();
            String done = String.format("Done: %d completed, %d skipped, %d failed, %d aborted, %s uploaded in %s",
                    result.done(), result.skipped(), result.failures().size(), result.aborted(),
                    PlanFile.humanSize(result.bytesUploaded()),
                    ProgressFormat.duration((System.currentTimeMillis() - started) / 1000));
            out.println(done);
            listener.logOnly("INFO", done);
            for (String f : result.failures()) {
                err.println("FAILED " + f);
                listener.logOnly("ERROR", "FAILED " + f);
            }
            String hint = null;
            if (result.cancelled()) {
                hint = "The run was stopped; files that were not finished will be uploaded again. "
                        + "Run apply again with the same plan file to finish.";
            } else if (!result.success()) {
                hint = "Some actions failed. Run plan and apply again to retry them.";
            }
            if (hint != null) {
                out.println(hint);
                listener.logOnly("INFO", hint);
            }
            return result.success() ? 0 : 1;
        } catch (IOException | RuntimeException e) {
            logFailure(listener, e);
            throw e;
        } finally {
            finishConsole(listener, out);
        }
    }

    /** Prints the first few skipped plan lines; all of them go to the log. */
    private static void printSkipped(List<String> skipped, PrintStream out, ConsoleProgress log) {
        final int shown = 20;
        for (int i = 0; i < skipped.size(); i++) {
            String line = "Skipped - " + skipped.get(i);
            if (i < shown) {
                out.println(line);
            }
            log.logOnly("INFO", line);
        }
        if (skipped.size() > shown) {
            out.println("... and " + (skipped.size() - shown) + " more skipped lines (see the log file).");
        }
    }

    private static int restore(AppSettings settings, List<String> args, PrintStream out, PrintStream err)
            throws IOException {
        List<String> positional = new ArrayList<>();
        String localRemote = null;
        Integer threads = null;
        Integer bigThreads = null;
        Long bigThresholdMb = null;
        boolean verbose = false;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--threads" -> threads = parseThreads(value(args, ++i, a));
                case "--big-threads" -> bigThreads = parseBigThreads(value(args, ++i, a));
                case "--big-threshold-mb" -> bigThresholdMb = parseBigThresholdMb(value(args, ++i, a));
                case "--verbose" -> verbose = true;
                case "--local-remote" -> localRemote = value(args, ++i, a); // testing: a folder plays OneDrive
                default -> {
                    if (a.startsWith("--")) {
                        throw new UsageException("Unknown option " + a);
                    }
                    positional.add(a);
                }
            }
        }
        if (positional.size() != 1) {
            throw new UsageException("restore needs <localPath> only; the OneDrive folder is oneDrivePath in "
                    + AppSettings.PROPERTIES_NAME);
        }
        TransferOptions options = transferOptions(settings, threads, bigThreads, bigThresholdMb);
        String remotePath = requireOneDrivePath(settings, err);
        if (remotePath == null) {
            return 1;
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
        ConsoleProgress listener = openConsole(settings, "restore", args, out, err, verbose, store);
        try {
            listener.logOnly("INFO", "Transfers: " + describe(options));
            CancellationToken token = new CancellationToken();
            installInterrupt(token, listener);
            out.println("Press Ctrl+C once to stop after the running transfers, twice to abort at once.");
            long started = System.currentTimeMillis();
            ExecutionResult result = new RestoreService(new KeyFile(keyPath), store)
                    .restore(remotePath, Path.of(positional.get(0)), options, listener, token);
            listener.finish();

            out.println();
            String done = String.format("Done: %d restored, %d skipped, %d failed, %d aborted, %s written in %s",
                    result.done(), result.skipped(), result.failures().size(), result.aborted(),
                    PlanFile.humanSize(result.bytesUploaded()),
                    ProgressFormat.duration((System.currentTimeMillis() - started) / 1000));
            out.println(done);
            listener.logOnly("INFO", done);
            for (String f : result.failures()) {
                err.println("FAILED " + f);
                listener.logOnly("ERROR", "FAILED " + f);
            }
            String hint = null;
            if (result.cancelled()) {
                hint = "The run was stopped; run restore again to continue (finished files are skipped).";
            } else if (!result.success()) {
                hint = "Some files failed. Run restore again to retry them.";
            }
            if (hint != null) {
                out.println(hint);
                listener.logOnly("INFO", hint);
            }
            return result.success() ? 0 : 1;
        } catch (IOException | RuntimeException e) {
            logFailure(listener, e);
            throw e;
        } finally {
            finishConsole(listener, out);
        }
    }

    private static int parseBigThreads(String v) {
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new UsageException("--big-threads needs a number");
        }
        if (n < 0 || n > 16) {
            throw new UsageException("--big-threads must be between 0 and 16");
        }
        return n;
    }

    private static long parseBigThresholdMb(String v) {
        long n;
        try {
            n = Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new UsageException("--big-threshold-mb needs a number");
        }
        if (n < 1) {
            throw new UsageException("--big-threshold-mb must be at least 1");
        }
        return n;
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

    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
