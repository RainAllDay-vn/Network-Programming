package com.fileshare.server.transfer;

import java.io.IOException;

/**
 * Work that continues on the session thread after a response has been sent. {@link #close()} runs
 * even if sending the response failed.
 */
public interface FollowUp extends AutoCloseable {

    void run() throws IOException;

    @Override
    void close();
}
