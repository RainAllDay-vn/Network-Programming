package com.fileshare.client.tui;

import java.io.IOException;

/**
 * One typed command of the client TUI. {@code args[0]} is the command name.
 */
@FunctionalInterface
interface Command {

    void run(String[] args) throws IOException;
}
