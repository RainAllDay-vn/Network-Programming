package com.fileshare.client.transfer;

import java.io.IOException;

/** A transfer that did not complete; the message says why and what can be done. */
public final class TransferException extends IOException {

    private final String code;

    public TransferException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
