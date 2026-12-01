package com.onedrivesync.remote;

import java.net.URI;
import java.util.function.Predicate;

/** Supplied by the caller: shows the login page to the user (opens a browser, or prints the URL). */
public interface AuthPrompter {

    void showLogin(URI loginUrl);

    /**
     * Lets the user finish the login on another computer: the sign-in page there ends on a
     * {@code http://localhost...?code=...} address that cannot be loaded, and the user pastes that address
     * here. Called right after {@link #showLogin}; the prompter should start listening for pasted text and
     * pass each piece to {@code onPasted}, which returns true when it was the callback and false if it was
     * not (so the user can try again).
     *
     * @return a handle that stops listening; it is called when the login has finished some other way
     */
    default Runnable listenForPastedCallback(Predicate<String> onPasted) {
        return () -> { };
    }
}
