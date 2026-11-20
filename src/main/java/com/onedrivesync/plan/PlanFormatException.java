package com.onedrivesync.plan;

import java.io.IOException;

/** The plan file is malformed or was edited in a way that is not allowed. */
public final class PlanFormatException extends IOException {

    public PlanFormatException(String message) {
        super(message);
    }
}
