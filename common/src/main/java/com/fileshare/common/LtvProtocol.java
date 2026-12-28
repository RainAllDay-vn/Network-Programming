package com.fileshare.common;

/**
 * Shared LTV (Length-Type-Value) wire constants for protocol v2.
 *
 * <pre>
 * +-------------------+---------------+---------------------------------------+
 * | Length N (4B BE)  | Type (1B)     | Payload (N - 1 bytes)                 |
 * +-------------------+---------------+---------------------------------------+
 * </pre>
 */
public final class LtvProtocol {

    /** Type 0x00: UTF-8 JSON envelope. */
    public static final byte TYPE_JSON = 0x00;
    /** Type 0x01: binary chunk. */
    public static final byte TYPE_BINARY_CHUNK = 0x01;
    /** Binary chunk subheader: 16B transfer UUID + 8B big-endian signed offset. */
    public static final int BINARY_SUBHEADER_BYTES = 24;

    private LtvProtocol() {
    }
}
