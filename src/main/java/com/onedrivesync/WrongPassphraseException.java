package com.onedrivesync;

import java.io.IOException;

/** The key file does not match the data already stored in the remote folder. */
public final class WrongPassphraseException extends IOException {

    public WrongPassphraseException() {
        super("Wrong passphrase: the key file does not match the encrypted data in OneDrive.");
    }
}
