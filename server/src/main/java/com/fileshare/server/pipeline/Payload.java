package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Strictly typed access to a request payload; any violation is {@code BAD_REQUEST}.
 * Unknown fields are ignored.
 */
public final class Payload {

    private final JsonNode node;

    Payload(JsonNode node) {
        this.node = node;
    }

    private static ApiException invalid(String field) {
        return new ApiException("BAD_REQUEST", "Field '" + field + "' is missing or invalid.");
    }

    private JsonNode field(String name) {
        JsonNode value = node == null || !node.isObject() ? null : node.get(name);
        return value == null || value.isNull() ? null : value;
    }

    public boolean has(String name) {
        return field(name) != null;
    }

    /** A required string whose length is within [min, max]. */
    public String text(String name, int min, int max) throws ApiException {
        JsonNode value = field(name);
        if (value == null || !value.isTextual()) {
            throw invalid(name);
        }
        String text = value.asText();
        if (text.length() < min || text.length() > max) {
            throw invalid(name);
        }
        return text;
    }

    public String optionalText(String name, int max, String fallback) throws ApiException {
        return has(name) ? text(name, 0, max) : fallback;
    }

    /** A required integer greater than zero. */
    public long id(String name) throws ApiException {
        long value = integer(name);
        if (value <= 0) {
            throw invalid(name);
        }
        return value;
    }

    /** A required integer that is zero or more. */
    public long size(String name) throws ApiException {
        long value = integer(name);
        if (value < 0) {
            throw invalid(name);
        }
        return value;
    }

    public long optionalInteger(String name, long min, long max, long fallback) throws ApiException {
        if (!has(name)) {
            return fallback;
        }
        long value = integer(name);
        if (value < min || value > max) {
            throw invalid(name);
        }
        return value;
    }

    public boolean bool(String name) throws ApiException {
        JsonNode value = field(name);
        if (value == null || !value.isBoolean()) {
            throw invalid(name);
        }
        return value.asBoolean();
    }

    public String oneOf(String name, String... allowed) throws ApiException {
        String value = text(name, 1, 64);
        for (String candidate : allowed) {
            if (candidate.equals(value)) {
                return value;
            }
        }
        throw invalid(name);
    }

    private long integer(String name) throws ApiException {
        JsonNode value = field(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid(name);
        }
        return value.asLong();
    }
}
