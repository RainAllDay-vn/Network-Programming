package com.fileshare.client.gui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Shared wiring for controller tests: a real {@link ClientController} against a
 * scripted {@link StubFileServer}, with recording UI listener.
 */
abstract class ControllerTestBase {

    protected StubFileServer server;
    protected ClientController controller;
    protected final List<String> notifications = new ArrayList<>();
    protected final List<String> disconnects = new ArrayList<>();
    protected final ConcurrentLinkedQueue<String> cacheChanges = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void setUpController() throws IOException {
        server = new StubFileServer();
        server.start();
        controller = new ClientController();
        controller.setUiListener(new ClientController.UiListener() {
            @Override
            public void onNotification(String eventName, String message) {
                notifications.add(message);
            }

            @Override
            public void onDisconnected(String reason) {
                disconnects.add(reason);
            }

            @Override
            public void onCachesChanged() {
                cacheChanges.add("changed");
            }
        });
    }

    @AfterEach
    void tearDownController() throws Exception {
        controller.close();
        server.close();
    }

    protected void connectAndLogin() throws Exception {
        controller.connect("127.0.0.1", server.port()).get(5, java.util.concurrent.TimeUnit.SECONDS);
        controller.login("alice", "secret".toCharArray()).get(5, java.util.concurrent.TimeUnit.SECONDS);
    }
}
