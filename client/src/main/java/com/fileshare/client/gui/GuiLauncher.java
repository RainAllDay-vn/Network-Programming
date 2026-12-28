package com.fileshare.client.gui;

import com.fileshare.common.GuiFonts;

import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;

/**
 * Launches the Swing GUI from {@link com.fileshare.client.ClientMain --gui}.
 *
 * <p>The GUI reuses the same client networking stack as the TUI: mandatory
 * TX/RX wire traces keep flowing to the terminal console via {@code WireLogger}.
 */
public final class GuiLauncher {

    private GuiLauncher() {
    }

    public static void launch(String host, int port) {
        if (GraphicsEnvironment.isHeadless()) {
            System.out.println("[CLIENT] GUI mode is not available in this headless environment (no display detected).");
            System.out.println("[CLIENT] Start the terminal TUI instead: run without --gui (e.g. ./run-client.sh).");
            return;
        }
        EventQueue.invokeLater(() -> {
            try {
                GuiFonts.apply();
                ClientController controller = new ClientController();
                new ClientGui(controller, host, port).setVisible(true);
            } catch (RuntimeException e) {
                System.err.println("[CLIENT] Failed to start GUI: " + e.getMessage());
            }
        });
    }
}
