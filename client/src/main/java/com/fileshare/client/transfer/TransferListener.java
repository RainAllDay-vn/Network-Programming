package com.fileshare.client.transfer;

/** Progress and information messages from a transfer. */
@FunctionalInterface
public interface TransferListener {

    void report(String message);
}
