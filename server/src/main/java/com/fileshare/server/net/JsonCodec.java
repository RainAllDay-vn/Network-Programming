package com.fileshare.server.net;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Jackson-backed JSON codec for Type 0x00 {@link Envelope} messages.
 */
public final class JsonCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, true);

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
            throw new ProtocolViolation("MALFORMED_JSON", "Empty JSON payload in Type 0x00 frame");
        }
        final JsonNode tree;
        try {
            tree = MAPPER.readTree(jsonText);
        } catch (JsonProcessingException e) {
            throw new ProtocolViolation("MALFORMED_JSON", "Malformed JSON: " + e.getOriginalMessage());
        }
        if (!tree.isObject()) {
            throw new ProtocolViolation("INVALID_ENVELOPE", "Envelope must be a JSON object");
        }
        final Envelope envelope;
        try {
            envelope = MAPPER.readerFor(Envelope.class).readValue(jsonText);
        } catch (IOException e) {
            throw new ProtocolViolation("INVALID_ENVELOPE", "Invalid envelope: unknown or wrongly typed field");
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
        try {
            // Strict decoding: invalid UTF-8 is rejected instead of being silently replaced.
            return decode(StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(frame.payloadCopy()))
                    .toString());
        } catch (CharacterCodingException e) {
            throw new ProtocolViolation("MALFORMED_JSON", "Payload is not valid UTF-8");
        }
    }

    public static void validate(Envelope env) throws ProtocolException {
        if (env.v() != Envelope.PROTOCOL_VERSION) {
            throw new ProtocolViolation("UNSUPPORTED_VERSION", "Unsupported protocol version v=" + env.v());
        }
        String kind = env.kind();
        if (kind == null) {
            throw new ProtocolViolation("INVALID_ENVELOPE", "Envelope missing 'kind'");
        }
        switch (kind) {
            case Envelope.KIND_REQUEST -> {
                if (isBlank(env.reqId())) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "REQUEST missing 'reqId'");
                }
                if (isBlank(env.cmd())) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "REQUEST missing 'cmd'");
                }
                if (env.ok() != null || env.event() != null || env.error() != null) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "REQUEST contains forbidden response/event fields");
                }
            }
            case Envelope.KIND_RESPONSE -> {
                if (isBlank(env.reqId())) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "RESPONSE missing 'reqId'");
                }
                if (isBlank(env.cmd())) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "RESPONSE missing 'cmd'");
                }
                if (env.ok() == null) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "RESPONSE missing 'ok'");
                }
                if (env.event() != null) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "RESPONSE contains forbidden 'event' field");
                }
                if (Boolean.TRUE.equals(env.ok()) && env.error() != null) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "Successful RESPONSE must not include 'error'");
                }
                if (Boolean.FALSE.equals(env.ok())) {
                    if (env.error() == null || isBlank(env.error().code()) || env.error().message() == null) {
                        throw new ProtocolViolation("INVALID_ENVELOPE", "Error RESPONSE missing valid 'error.code' or 'error.message'");
                    }
                }
            }
            case Envelope.KIND_EVENT -> {
                if (isBlank(env.event())) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "EVENT missing 'event'");
                }
                if (env.reqId() != null || env.cmd() != null || env.ok() != null || env.error() != null) {
                    throw new ProtocolViolation("INVALID_ENVELOPE", "EVENT contains forbidden request/response fields");
                }
            }
            default -> throw new ProtocolViolation("INVALID_ENVELOPE", "Unknown envelope kind: " + kind);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
