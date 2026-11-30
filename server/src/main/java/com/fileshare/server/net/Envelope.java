package com.fileshare.server.net;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Type 0x00 JSON message envelope matching Slide 8 of Slide_HUST.tex.
 *
 * <p>Supports {@code REQUEST}, {@code RESPONSE}, and {@code EVENT} messages under protocol version {@code 1}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"v", "kind", "reqId", "cmd", "ok", "event", "payload", "error"})
public final class Envelope {

    public static final int PROTOCOL_VERSION = 1;
    public static final String KIND_REQUEST = "REQUEST";
    public static final String KIND_RESPONSE = "RESPONSE";
    public static final String KIND_EVENT = "EVENT";

    @JsonProperty("v")
    private int v;

    @JsonProperty("kind")
    private String kind;

    @JsonProperty("reqId")
    private String reqId;

    @JsonProperty("cmd")
    private String cmd;

    @JsonProperty("ok")
    private Boolean ok;

    @JsonProperty("event")
    private String event;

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
            int v,
            String kind,
            String reqId,
            String cmd,
            Boolean ok,
            String event,
            JsonNode payload,
            ErrorInfo error) {
        this.v = v;
        this.kind = kind;
        this.reqId = reqId;
        this.cmd = cmd;
        this.ok = ok;
        this.event = event;
        this.payload = payload;
        this.error = error;
    }

    public static Envelope request(String reqId, String cmd, JsonNode payload) {
        return new Envelope(
                PROTOCOL_VERSION,
                KIND_REQUEST,
                requireNonBlank(reqId, "reqId"),
                requireNonBlank(cmd, "cmd"),
                null,
                null,
                payload,
                null);
    }

    public static Envelope ok(String reqId, String cmd, JsonNode payload) {
        return new Envelope(
                PROTOCOL_VERSION,
                KIND_RESPONSE,
                requireNonBlank(reqId, "reqId"),
                requireNonBlank(cmd, "cmd"),
                Boolean.TRUE,
                null,
                payload,
                null);
    }

    public static Envelope error(String reqId, String cmd, String code, String message) {
        return new Envelope(
                PROTOCOL_VERSION,
                KIND_RESPONSE,
                requireNonBlank(reqId, "reqId"),
                requireNonBlank(cmd, "cmd"),
                Boolean.FALSE,
                null,
                null,
                new ErrorInfo(requireNonBlank(code, "code"), Objects.requireNonNull(message, "message")));
    }

    public static Envelope event(String event, JsonNode payload) {
        return new Envelope(
                PROTOCOL_VERSION,
                KIND_EVENT,
                null,
                null,
                null,
                requireNonBlank(event, "event"),
                payload,
                null);
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        return value;
    }

    public int v() {
        return v;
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

    public Boolean ok() {
        return ok;
    }

    @JsonIgnore
    public boolean isOk() {
        return Boolean.TRUE.equals(ok);
    }

    public String event() {
        return event;
    }

    public JsonNode payload() {
        return payload;
    }

    public ErrorInfo error() {
        return error;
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
