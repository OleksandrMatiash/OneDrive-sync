package com.onedrivesync.crypto;

import java.io.IOException;

/** Supplied by the caller; normally reads the key file. */
public interface PasswordProvider {

    String passphrase() throws IOException;
}
