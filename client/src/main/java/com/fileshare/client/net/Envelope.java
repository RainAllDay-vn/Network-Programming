package com.fileshare.client.net;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Type 0x00 JSON message envelope for protocol v2.
 *
 * <p>Supports {@code REQUEST}, {@code RESPONSE}, and {@code EVENT} messages without legacy
 * {@code v}, {@code ok}, or response {@code cmd} wire fields.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(
        fieldVisibility = JsonAutoDetect.Visibility.NONE,
        getterVisibility = JsonAutoDetect.Visibility.NONE,
        isGetterVisibility = JsonAutoDetect.Visibility.NONE,
        setterVisibility = JsonAutoDetect.Visibility.NONE,
        creatorVisibility = JsonAutoDetect.Visibility.NONE
)
@JsonPropertyOrder({"kind", "reqId", "cmd", "event", "eventId", "payload", "error"})
public final class Envelope {

    /**
     * Temporary compile bridge for legacy v1 tests until Task 7 updates them.
     */
    @Deprecated
    public static final int PROTOCOL_VERSION = 2;

    public static final String KIND_REQUEST = "REQUEST";
    public static final String KIND_RESPONSE = "RESPONSE";
    public static final String KIND_EVENT = "EVENT";

    @JsonProperty("kind")
    private String kind;

    @JsonProperty("reqId")
    private String reqId;

    @JsonProperty("cmd")
    private String cmd;

    @JsonProperty("event")
    private String event;

    @JsonProperty("eventId")
    private Long eventId;

    @JsonProperty("payload")
    private JsonNode payload;

    @JsonProperty("error")
    private ErrorInfo error;

    /**
     * Default constructor for Jackson deserialization.
     */
    public Envelope() {
    }

    private Envelope(
            String kind,
            String reqId,
            String cmd,
            String event,
            Long eventId,
            JsonNode payload,
            ErrorInfo error) {
        this.kind = kind;
        this.reqId = reqId;
        this.cmd = cmd;
        this.event = event;
        this.eventId = eventId;
        this.payload = payload;
        this.error = error;
    }

    public static Envelope request(String reqId, String cmd, JsonNode payload) {
        return new Envelope(
                KIND_REQUEST,
                requireNonBlank(reqId, "reqId"),
                requireNonBlank(cmd, "cmd"),
                null,
                null,
                payload,
                null);
    }

    public static Envelope ok(String reqId, JsonNode payload) {
        return new Envelope(
                KIND_RESPONSE,
                requireNonBlank(reqId, "reqId"),
                null,
                null,
                null,
                payload,
                null);
    }

    /**
     * Temporary v1 compile bridge; delegates to {@link #ok(String, JsonNode)}.
     */
    @Deprecated
    public static Envelope ok(String reqId, String cmd, JsonNode payload) {
        return ok(reqId, payload);
    }

    public static Envelope error(String reqId, String code, String message) {
        return new Envelope(
                KIND_RESPONSE,
                requireNonBlank(reqId, "reqId"),
                null,
                null,
                null,
                null,
                new ErrorInfo(requireNonBlank(code, "code"), Objects.requireNonNull(message, "message")));
    }

    /**
     * Temporary v1 compile bridge; delegates to {@link #error(String, String, String)}.
     */
    @Deprecated
    public static Envelope error(String reqId, String cmd, String code, String message) {
        return error(reqId, code, message);
    }

    /**
     * Creates an ephemeral {@code EVENT} envelope without {@code eventId} (e.g., {@code TRANSFER_FAILED}).
     */
    public static Envelope event(String event, JsonNode payload) {
        return new Envelope(
                KIND_EVENT,
                null,
                null,
                requireNonBlank(event, "event"),
                null,
                payload,
                null);
    }

    /**
     * Creates a persisted {@code EVENT} envelope with {@code eventId >= 1}.
     */
    public static Envelope event(long eventId, String event, JsonNode payload) {
        if (eventId <= 0) {
            throw new IllegalArgumentException("eventId must be >= 1, got: " + eventId);
        }
        return new Envelope(
                KIND_EVENT,
                null,
                null,
                requireNonBlank(event, "event"),
                eventId,
                payload,
                null);
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        return value;
    }

    public String kind() {
        return kind;
    }

    public String reqId() {
        return reqId;
    }

    public String cmd() {
        return cmd;
    }

    public String event() {
        return event;
    }

    public Long eventId() {
        return eventId;
    }

    public JsonNode payload() {
        return payload;
    }

    public ErrorInfo error() {
        return error;
    }

    public boolean isOk() {
        return KIND_RESPONSE.equals(kind) && error == null;
    }

    /**
     * Temporary compile bridge for legacy v1 tests until updated.
     */
    @Deprecated
    public int v() {
        return PROTOCOL_VERSION;
    }

    /**
     * Temporary compile bridge for legacy v1 tests until updated.
     */
    @Deprecated
    public Boolean ok() {
        return KIND_RESPONSE.equals(kind) ? (error == null) : null;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonPropertyOrder({"code", "message"})
    public static final class ErrorInfo {

        @JsonProperty("code")
        private String code;

        @JsonProperty("message")
        private String message;

        public ErrorInfo() {
        }

        public ErrorInfo(String code, String message) {
            this.code = code;
            this.message = message;
        }

        public String code() {
            return code;
        }

        public String message() {
            return message;
        }
    }
}
