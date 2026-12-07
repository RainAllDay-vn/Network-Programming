package com.fileshare.server.net;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.net.ProtocolException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnvelopeAndJsonCodecTest {

    @Test
    void connectionStateIncludesNegotiated() {
        assertEquals(ConnectionState.DISCONNECTED, ConnectionState.valueOf("DISCONNECTED"));
        assertEquals(ConnectionState.CONNECTED, ConnectionState.valueOf("CONNECTED"));
        assertEquals(ConnectionState.NEGOTIATED, ConnectionState.valueOf("NEGOTIATED"));
        assertEquals(ConnectionState.AUTHENTICATED, ConnectionState.valueOf("AUTHENTICATED"));
        assertEquals(4, ConnectionState.values().length);
    }

    @Test
    void roundTripsRequestResponseAndEventThroughFrame() throws ProtocolException, JsonProcessingException {
        ObjectNode reqPayload = JsonCodec.newObject().put("username", "alice");
        Envelope req = Envelope.request("req-1", "AUTH_LOGIN", reqPayload);
        String reqJson = JsonCodec.encode(req);
        JsonNode reqTree = JsonCodec.mapper().readTree(reqJson);
        assertFalse(reqTree.has("v"));
        assertFalse(reqTree.has("ok"));
        assertFalse(reqTree.has("eventId"));

        Envelope decodedReq = JsonCodec.fromFrame(JsonCodec.toFrame(req));
        assertEquals(Envelope.KIND_REQUEST, decodedReq.kind());
        assertEquals("req-1", decodedReq.reqId());
        assertEquals("AUTH_LOGIN", decodedReq.cmd());
        assertEquals("alice", decodedReq.payload().get("username").asText());
        assertFalse(decodedReq.isOk());
        assertNull(decodedReq.error());
        assertNull(decodedReq.event());
        assertNull(decodedReq.eventId());

        Envelope okResp = Envelope.ok("req-1", JsonCodec.newObject().put("userId", 7));
        String okJson = JsonCodec.encode(okResp);
        JsonNode okTree = JsonCodec.mapper().readTree(okJson);
        assertFalse(okTree.has("v"));
        assertFalse(okTree.has("cmd"));
        assertFalse(okTree.has("ok"));
        assertTrue(okTree.has("payload"));

        Envelope decodedOk = JsonCodec.decode(okJson);
        assertEquals(Envelope.KIND_RESPONSE, decodedOk.kind());
        assertEquals("req-1", decodedOk.reqId());
        assertNull(decodedOk.cmd());
        assertTrue(decodedOk.isOk());
        assertEquals(7, decodedOk.payload().get("userId").asInt());
        assertNull(decodedOk.error());

        Envelope errResp = Envelope.error("req-2", "NOT_FOUND", "missing");
        String errJson = JsonCodec.encode(errResp);
        JsonNode errTree = JsonCodec.mapper().readTree(errJson);
        assertFalse(errTree.has("v"));
        assertFalse(errTree.has("cmd"));
        assertFalse(errTree.has("ok"));
        assertFalse(errTree.has("payload"));
        assertTrue(errTree.has("error"));

        Envelope decodedErr = JsonCodec.decode(errJson);
        assertEquals(Envelope.KIND_RESPONSE, decodedErr.kind());
        assertFalse(decodedErr.isOk());
        assertNull(decodedErr.cmd());
        assertNull(decodedErr.payload());
        assertNotNull(decodedErr.error());
        assertEquals("NOT_FOUND", decodedErr.error().code());
        assertEquals("missing", decodedErr.error().message());

        Envelope persistedEv = Envelope.event(42L, "GROUP_FILE_ADDED", JsonCodec.newObject().put("groupId", 3));
        Envelope decodedPersistedEv = JsonCodec.decode(JsonCodec.encode(persistedEv));
        assertEquals(Envelope.KIND_EVENT, decodedPersistedEv.kind());
        assertEquals(42L, decodedPersistedEv.eventId());
        assertEquals("GROUP_FILE_ADDED", decodedPersistedEv.event());
        assertEquals(3, decodedPersistedEv.payload().get("groupId").asInt());
        assertNull(decodedPersistedEv.reqId());
        assertNull(decodedPersistedEv.cmd());

        Envelope ephemeralEv = Envelope.event("TRANSFER_FAILED", JsonCodec.newObject().put("reason", "io"));
        String ephJson = JsonCodec.encode(ephemeralEv);
        JsonNode ephTree = JsonCodec.mapper().readTree(ephJson);
        assertFalse(ephTree.has("eventId"));
        Envelope decodedEphemeralEv = JsonCodec.decode(ephJson);
        assertEquals(Envelope.KIND_EVENT, decodedEphemeralEv.kind());
        assertNull(decodedEphemeralEv.eventId());
        assertEquals("TRANSFER_FAILED", decodedEphemeralEv.event());
        assertEquals("io", decodedEphemeralEv.payload().get("reason").asText());
    }

    @Test
    void rejectsLegacyV1FieldsAndUnknownJsonFields() {
        String withV1 = "{\"v\":1,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(withV1));

        String withV2 = "{\"v\":2,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(withV2));

        String respWithOk = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"ok\":true,\"payload\":{}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithOk));

        String respWithCmd = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"payload\":{}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithCmd));

        String unknownField = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"extra\":true}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(unknownField));
    }

    @Test
    void rejectsForbiddenCrossKindFieldsAndInvalidEventIds() {
        String reqWithEvent = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"event\":\"EV\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(reqWithEvent));

        String reqWithEventId = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"eventId\":1}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(reqWithEventId));

        String reqWithError = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\","
                + "\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"nope\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(reqWithError));

        String eventWithReqId = "{\"kind\":\"EVENT\",\"event\":\"JOIN_ACCEPTED\",\"reqId\":\"r1\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithReqId));

        String eventWithCmd = "{\"kind\":\"EVENT\",\"event\":\"JOIN_ACCEPTED\",\"cmd\":\"GROUP_JOIN_REVIEW\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithCmd));

        String eventWithError = "{\"kind\":\"EVENT\",\"event\":\"JOIN_ACCEPTED\","
                + "\"error\":{\"code\":\"X\",\"message\":\"Y\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithError));

        String eventWithZeroId = "{\"kind\":\"EVENT\",\"eventId\":0,\"event\":\"JOIN_ACCEPTED\",\"payload\":{}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithZeroId));

        String eventWithNegId = "{\"kind\":\"EVENT\",\"eventId\":-5,\"event\":\"JOIN_ACCEPTED\",\"payload\":{}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithNegId));

        String respWithEvent = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"payload\":{},\"event\":\"E\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithEvent));

        String respWithEventId = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"payload\":{},\"eventId\":1}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithEventId));
    }

    @Test
    void rejectsInvalidResponsePayloadErrorCombinationsAndMalformedPayloads() throws ProtocolException {
        String respWithBoth = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"payload\":{\"a\":1},"
                + "\"error\":{\"code\":\"X\",\"message\":\"Y\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithBoth));

        String respWithNeither = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithNeither));

        String respWithNullPayloadOnly = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"payload\":null}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithNullPayloadOnly));

        String errorRespMissingCode = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\","
                + "\"error\":{\"message\":\"failed\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(errorRespMissingCode));

        String errorRespBlankCode = "{\"kind\":\"RESPONSE\",\"reqId\":\"r1\","
                + "\"error\":{\"code\":\"  \",\"message\":\"failed\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(errorRespBlankCode));

        assertThrows(ProtocolException.class, () -> JsonCodec.decode(null));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("   "));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("{not-json"));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("{\"kind\":\"UNKNOWN\"}"));

        LtvFrame binaryFrame = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{1, 2, 3});
        assertThrows(ProtocolException.class, () -> JsonCodec.fromFrame(binaryFrame));
    }

    @Test
    void envelopeFactoriesValidateArguments() {
        assertThrows(IllegalArgumentException.class, () -> Envelope.request(" ", "CMD", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.request("r1", "", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.ok(" ", JsonCodec.newObject()));
        assertThrows(IllegalArgumentException.class, () -> Envelope.error("r1", " ", "msg"));
        assertThrows(NullPointerException.class, () -> Envelope.error("r1", "CODE", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event("", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event(0L, "EV", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event(-1L, "EV", null));
    }
}
