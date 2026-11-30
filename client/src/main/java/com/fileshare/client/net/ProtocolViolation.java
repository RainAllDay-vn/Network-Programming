package com.fileshare.client.net;

import java.net.ProtocolException;

/**
 * A frame or envelope that breaks the protocol; {@link #code()} is sent in {@code PROTOCOL_ERROR}.
 */
public final class ProtocolViolation extends ProtocolException {

    private final String code;

    public ProtocolViolation(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
