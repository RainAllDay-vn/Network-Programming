package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;

/**
 * Executes one command and returns the success payload.
 */
@FunctionalInterface
public interface CommandHandler {

    ObjectNode handle(ClientSession session, Payload payload) throws ApiException;
}
