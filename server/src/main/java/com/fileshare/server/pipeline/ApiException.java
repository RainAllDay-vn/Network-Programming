package com.fileshare.server.pipeline;

/**
 * A rejected request: becomes a {@code RESPONSE} with {@code ok:false} and this error code.
 */
public final class ApiException extends Exception {

    private final String code;

    public ApiException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
