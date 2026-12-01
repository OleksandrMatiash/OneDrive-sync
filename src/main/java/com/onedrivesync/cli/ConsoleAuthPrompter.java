package com.onedrivesync.cli;

import com.onedrivesync.remote.AuthPrompter;

import java.awt.Desktop;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Shows the sign-in address and lets the user finish the login in either of two ways:
 * <ul>
 *   <li>on this computer: the browser is opened and its redirect reaches the local server;</li>
 *   <li>on another computer: the user copies the address, signs in there, and pastes the address that the
 *       browser ends up on ({@code http://localhost:...?code=...}, which cannot be loaded there) here.</li>
 * </ul>
 */
final class ConsoleAuthPrompter implements AuthPrompter {

    private final PrintStream out;
    private final ConsoleInput input;
    private final boolean openBrowser;

    ConsoleAuthPrompter(PrintStream out, ConsoleInput input, boolean openBrowser) {
        this.out = out;
        this.input = input;
        this.openBrowser = openBrowser;
    }

    @Override
    public void showLogin(URI url) {
        out.println();
        out.println("Sign in to OneDrive. Open this address in a browser (on this or on another computer):");
        out.println();
        out.println(url);
        out.println();
        out.println("After you sign in, the browser goes to an address that starts with http://localhost");
        out.println("(on another computer the page will not load - that is expected).");
        out.println("If you signed in on another computer, copy that address from the browser's address bar");
        out.println("and paste it here, then press Enter.");
        out.flush();
        if (!openBrowser) {
            return;
        }
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(url);
                out.println("(The browser was opened on this computer; if you sign in here, nothing needs pasting.)");
            }
        } catch (IOException | RuntimeException e) {
            // the address has been printed; the user can open it by hand
        }
        out.flush();
    }

    @Override
    public Runnable listenForPastedCallback(Predicate<String> onPasted) {
        AtomicBoolean stop = new AtomicBoolean();
        Thread t = new Thread(() -> {
            try {
                while (!stop.get()) {
                    String line = input.poll(300);
                    if (line == null) {
                        continue;
                    }
                    if (line == ConsoleInput.END) {
                        return; // no console input: only the browser redirect can finish the login
                    }
                    if (stop.get()) {
                        input.unread(line); // the login finished meanwhile; this line is not for us
                        return;
                    }
                    if (line.isBlank()) {
                        continue;
                    }
                    if (onPasted.test(line)) {
                        out.println("Got it, signing in ...");
                        out.flush();
                        return;
                    }
                    out.println("That is not the address from the browser (it must contain code=...). "
                            + "Paste the whole address, or sign in again.");
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "login-paste");
        t.setDaemon(true);
        t.start();
        return () -> {
            stop.set(true);
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }
}
