package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;

/**
 * Routes decoded Type 0x00 {@link Envelope} requests through validation and command execution.
 */
public final class RequestRouter {

    public Envelope route(ClientSession session, Envelope request) {
        if (!Envelope.KIND_REQUEST.equals(request.kind())) {
            return Envelope.error(
                    safeReqId(request),
                    safeCmd(request),
                    "BAD_REQUEST",
                    "Expected REQUEST envelope, got: " + request.kind());
        }

        String reqId = request.reqId();
        String cmd = request.cmd();

        return switch (cmd) {
            case "HEARTBEAT_PING" -> handleHeartbeatPing(reqId, request.payload());
            default -> Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd);
        };
    }

    private Envelope handleHeartbeatPing(String reqId, JsonNode payload) {
        ObjectNode responsePayload = JsonCodec.newObject();
        responsePayload.put("pong", true);
        if (payload != null && payload.isObject() && payload.has("timestamp")) {
            responsePayload.set("timestamp", payload.get("timestamp"));
        }
        responsePayload.put("serverTime", System.currentTimeMillis());
        return Envelope.ok(reqId, "HEARTBEAT_PING", responsePayload);
    }

    private static String safeReqId(Envelope env) {
        return (env.reqId() != null && !env.reqId().isBlank()) ? env.reqId() : "n/a";
    }

    private static String safeCmd(Envelope env) {
        return (env.cmd() != null && !env.cmd().isBlank()) ? env.cmd() : "UNKNOWN";
    }
}
