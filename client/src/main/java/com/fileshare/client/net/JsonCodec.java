package com.fileshare.client.net;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.ProtocolException;
import java.util.Objects;

/**
 * Jackson-backed JSON codec for Type 0x00 {@link Envelope} messages.
 */
public final class JsonCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    private JsonCodec() {
    }

    public static ObjectNode newObject() {
        return MAPPER.createObjectNode();
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * Serializes an {@link Envelope} to compact single-line JSON.
     */
    public static String encode(Envelope envelope) throws ProtocolException {
        Objects.requireNonNull(envelope, "envelope");
        validate(envelope);
        try {
            return MAPPER.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new ProtocolException("Failed to serialize JSON envelope: " + e.getMessage());
        }
    }

    /**
     * Wraps a serialized {@link Envelope} into a Type 0x00 {@link LtvFrame}.
     */
    public static LtvFrame toFrame(Envelope envelope) throws ProtocolException {
        return LtvFrame.json(encode(envelope));
    }

    /**
     * Parses and strictly validates a JSON string as an {@link Envelope}.
     */
    public static Envelope decode(String jsonText) throws ProtocolException {
        if (jsonText == null || jsonText.isBlank()) {
            throw new ProtocolException("Empty JSON payload in Type 0x00 frame");
        }
        final Envelope envelope;
        try {
            envelope = MAPPER.readValue(jsonText, Envelope.class);
        } catch (JsonProcessingException e) {
            throw new ProtocolException("Malformed JSON envelope: " + e.getOriginalMessage());
        }
        validate(envelope);
        return envelope;
    }

    /**
     * Decodes a Type 0x00 {@link LtvFrame} into a validated {@link Envelope}.
     */
    public static Envelope fromFrame(LtvFrame frame) throws ProtocolException {
        Objects.requireNonNull(frame, "frame");
        if (!frame.isJson()) {
            throw new ProtocolException("Expected Type 0x00 JSON frame, got type: " + frame.type());
        }
        return decode(frame.jsonText());
    }

    public static void validate(Envelope env) throws ProtocolException {
        String kind = env.kind();
        if (kind == null) {
            throw new ProtocolException("Envelope missing 'kind'");
        }
        switch (kind) {
            case Envelope.KIND_REQUEST -> {
                if (isBlank(env.reqId())) {
                    throw new ProtocolException("REQUEST missing 'reqId'");
                }
                if (isBlank(env.cmd())) {
                    throw new ProtocolException("REQUEST missing 'cmd'");
                }
                if (env.event() != null || env.eventId() != null || env.error() != null) {
                    throw new ProtocolException("REQUEST contains forbidden response/event fields");
                }
            }
            case Envelope.KIND_RESPONSE -> {
                if (isBlank(env.reqId())) {
                    throw new ProtocolException("RESPONSE missing 'reqId'");
                }
                if (env.cmd() != null) {
                    throw new ProtocolException("RESPONSE contains forbidden 'cmd' field");
                }
                if (env.event() != null || env.eventId() != null) {
                    throw new ProtocolException("RESPONSE contains forbidden event fields");
                }
                boolean hasPayload = env.payload() != null && !env.payload().isNull();
                boolean hasError = env.error() != null;
                if (env.payload() != null && hasError) {
                    throw new ProtocolException("RESPONSE must not contain both 'payload' and 'error'");
                }
                if (!hasPayload && !hasError) {
                    throw new ProtocolException("RESPONSE must contain either 'payload' or 'error'");
                }
                if (hasError && (isBlank(env.error().code()) || env.error().message() == null)) {
                    throw new ProtocolException("Error RESPONSE missing valid 'error.code' or 'error.message'");
                }
            }
            case Envelope.KIND_EVENT -> {
                if (isBlank(env.event())) {
                    throw new ProtocolException("EVENT missing 'event'");
                }
                if (env.eventId() != null && env.eventId() <= 0) {
                    throw new ProtocolException("EVENT 'eventId' must be > 0, got: " + env.eventId());
                }
                if (env.reqId() != null || env.cmd() != null || env.error() != null) {
                    throw new ProtocolException("EVENT contains forbidden request/response fields");
                }
            }
            default -> throw new ProtocolException("Unknown envelope kind: " + kind);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
