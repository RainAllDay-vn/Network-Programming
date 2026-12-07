package com.fileshare.server.net;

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
    void roundTripsRequestResponseAndEventThroughFrame() throws ProtocolException {
        ObjectNode reqPayload = JsonCodec.newObject().put("username", "alice");
        Envelope req = Envelope.request("req-1", "AUTH_LOGIN", reqPayload);
        Envelope decodedReq = JsonCodec.fromFrame(JsonCodec.toFrame(req));
        assertEquals(1, decodedReq.v());
        assertEquals(Envelope.KIND_REQUEST, decodedReq.kind());
        assertEquals("req-1", decodedReq.reqId());
        assertEquals("AUTH_LOGIN", decodedReq.cmd());
        assertEquals("alice", decodedReq.payload().get("username").asText());
        assertNull(decodedReq.ok());
        assertNull(decodedReq.error());
        assertNull(decodedReq.event());

        Envelope okResp = Envelope.ok("req-1", "AUTH_LOGIN", JsonCodec.newObject().put("userId", 7));
        Envelope decodedOk = JsonCodec.decode(JsonCodec.encode(okResp));
        assertTrue(decodedOk.isOk());
        assertEquals(7, decodedOk.payload().get("userId").asInt());

        Envelope errResp = Envelope.error("req-2", "AUTH_LOGIN", "INVALID_CREDENTIALS", "Bad password");
        Envelope decodedErr = JsonCodec.decode(JsonCodec.encode(errResp));
        assertFalse(decodedErr.isOk());
        assertEquals(Boolean.FALSE, decodedErr.ok());
        assertNotNull(decodedErr.error());
        assertEquals("INVALID_CREDENTIALS", decodedErr.error().code());
        assertEquals("Bad password", decodedErr.error().message());

        Envelope ev = Envelope.event("JOIN_REQUESTED", JsonCodec.newObject().put("groupId", 3));
        Envelope decodedEv = JsonCodec.decode(JsonCodec.encode(ev));
        assertEquals(Envelope.KIND_EVENT, decodedEv.kind());
        assertEquals("JOIN_REQUESTED", decodedEv.event());
        assertEquals(3, decodedEv.payload().get("groupId").asInt());
        assertNull(decodedEv.reqId());
        assertNull(decodedEv.cmd());
    }

    @Test
    void rejectsUnsupportedVersionAndUnknownJsonFields() {
        String badVersion = "{\"v\":2,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(badVersion));

        String zeroVersion = "{\"v\":0,\"kind\":\"EVENT\",\"event\":\"PING\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(zeroVersion));

        String unknownField = "{\"v\":1,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"extra\":true}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(unknownField));
    }

    @Test
    void rejectsForbiddenCrossKindFields() {
        String reqWithOk = "{\"v\":1,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"ok\":true}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(reqWithOk));

        String reqWithError = "{\"v\":1,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\","
                + "\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"nope\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(reqWithError));

        String reqWithEvent = "{\"v\":1,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\",\"event\":\"EV\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(reqWithEvent));

        String eventWithReqId = "{\"v\":1,\"kind\":\"EVENT\",\"event\":\"JOIN_ACCEPTED\",\"reqId\":\"r1\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithReqId));

        String eventWithCmd = "{\"v\":1,\"kind\":\"EVENT\",\"event\":\"JOIN_ACCEPTED\",\"cmd\":\"GROUP_JOIN_REVIEW\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithCmd));

        String eventWithOk = "{\"v\":1,\"kind\":\"EVENT\",\"event\":\"JOIN_ACCEPTED\",\"ok\":true}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(eventWithOk));

        String respWithEvent = "{\"v\":1,\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"PING\",\"ok\":true,\"event\":\"E\"}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(respWithEvent));
    }

    @Test
    void rejectsErrorResponseMissingErrorCodeOrMalformedPayloads() throws ProtocolException {
        String errorRespNoErrorObject = "{\"v\":1,\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\",\"ok\":false}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(errorRespNoErrorObject));

        String errorRespMissingCode = "{\"v\":1,\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\",\"ok\":false,"
                + "\"error\":{\"message\":\"failed\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(errorRespMissingCode));

        String errorRespBlankCode = "{\"v\":1,\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\",\"ok\":false,"
                + "\"error\":{\"code\":\"  \",\"message\":\"failed\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(errorRespBlankCode));

        String okRespWithError = "{\"v\":1,\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\",\"ok\":true,"
                + "\"error\":{\"code\":\"X\",\"message\":\"Y\"}}";
        assertThrows(ProtocolException.class, () -> JsonCodec.decode(okRespWithError));

        assertThrows(ProtocolException.class, () -> JsonCodec.decode(null));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("   "));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("{not-json"));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("{\"v\":1,\"kind\":\"UNKNOWN\"}"));

        LtvFrame binaryFrame = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{1, 2, 3});
        assertThrows(ProtocolException.class, () -> JsonCodec.fromFrame(binaryFrame));
    }

    @Test
    void envelopeFactoriesValidateNonBlankIdentifiers() {
        assertThrows(IllegalArgumentException.class, () -> Envelope.request(" ", "CMD", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.request("r1", "", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.error("r1", "CMD", " ", "msg"));
        assertThrows(NullPointerException.class, () -> Envelope.error("r1", "CMD", "CODE", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event("", null));
    }
}
