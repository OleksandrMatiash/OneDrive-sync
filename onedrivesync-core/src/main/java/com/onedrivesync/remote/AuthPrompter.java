package com.onedrivesync.remote;

import java.net.URI;

/** Supplied by the caller: shows the login page to the user (opens a browser, or prints the URL). */
public interface AuthPrompter {

    void showLogin(URI loginUrl);
}
