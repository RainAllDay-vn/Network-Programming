package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.JsonCodec;

import java.util.List;
import java.util.function.Function;

/** The shared {@code offset}/{@code limit} shape of list responses. */
final class Page {

    static final int DEFAULT_LIMIT = 200;
    static final int MAX_LIMIT = 500;

    private final int offset;
    private final int limit;

    private Page(int offset, int limit) {
        this.offset = offset;
        this.limit = limit;
    }

    static Page from(Payload payload) throws ApiException {
        return new Page(
                (int) payload.optionalInteger("offset", 0, Integer.MAX_VALUE, 0),
                (int) payload.optionalInteger("limit", 1, MAX_LIMIT, DEFAULT_LIMIT));
    }

    <T> ObjectNode render(String field, List<T> items, Function<T, ObjectNode> toJson) {
        ObjectNode result = JsonCodec.newObject();
        result.put("total", items.size());
        ArrayNode array = result.putArray(field);
        items.stream().skip(offset).limit(limit).map(toJson).forEach(array::add);
        return result;
    }
}
