package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;

import java.io.BufferedReader;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;

/**
 * Shared console I/O and request helper for the command modules.
 */
final class Console {

    static final Duration NORMAL_TIMEOUT = Duration.ofSeconds(10);
    static final Duration LONG_TIMEOUT = Duration.ofMinutes(5);

    private final ServerConnection connection;
    private final BufferedReader reader;

    Console(ServerConnection connection, BufferedReader reader) {
        this.connection = connection;
        this.reader = reader;
    }

    ServerConnection connection() {
        return connection;
    }

    void print(String message) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println(message);
            System.out.flush();
        }
    }

    /** Returns the argument at {@code index}, prompting for it when the command line omitted it. */
    String argument(String[] args, int index, String label) throws IOException {
        if (index < args.length) {
            return args[index];
        }
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.print(label + ": ");
            System.out.flush();
        }
        String line = reader.readLine();
        if (line == null) {
            throw new IOException("Input closed");
        }
        return line.trim();
    }

    long number(String[] args, int index, String label) throws IOException {
        String text = argument(args, index, label);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a number: " + text);
        }
    }

    Optional<Envelope> call(String cmd, ObjectNode payload) throws IOException {
        return call(cmd, payload, NORMAL_TIMEOUT);
    }

    /** Sends a request, prints the outcome and returns the response only when it succeeded. */
    Optional<Envelope> call(String cmd, ObjectNode payload, Duration timeout) throws IOException {
        if (!connection.isConnected()) {
            print("[CLIENT] Not connected. Run 'connect' first.");
            return Optional.empty();
        }
        long start = System.nanoTime();
        Envelope response = connection.sendRequest(cmd, payload, timeout);
        double millis = (System.nanoTime() - start) / 1_000_000.0;
        if (!response.isOk()) {
            print(String.format("[CLIENT] %s ERROR (%.2f ms) code=%s message=%s",
                    cmd, millis, response.error().code(), response.error().message()));
            return Optional.empty();
        }
        print(String.format("[CLIENT] %s OK (%.2f ms)", cmd, millis));
        return Optional.of(response);
    }

    static ObjectNode payload() {
        return JsonCodec.newObject();
    }
}
