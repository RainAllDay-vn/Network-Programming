package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Arrays;

/**
 * Registration, login, logout, ping and account management.
 */
final class AccountCommands {

    private final Console console;
    private final ClientState state;

    AccountCommands(Console console, ClientState state) {
        this.console = console;
        this.state = state;
    }

    void register(ClientTui tui) {
        tui.section("Account");
        tui.add("register [user] [pass] [full name]", "Create an account", this::createAccount, "2");
        tui.add("login [user] [pass]", "Log in", this::login, "3");
        tui.add("logout", "Log out", this::logout, "4");
        tui.add("ping", "Send HEARTBEAT_PING", this::ping, "5");
        tui.add("account", "Show my account", this::info);
        tui.add("setname [full name]", "Change my full name", this::rename);
        tui.add("passwd [old] [new]", "Change my password", this::password);
    }

    private void createAccount(String[] args) throws IOException {
        String username = console.argument(args, 1, "Username (3-32 chars)");
        String password = console.argument(args, 2, "Password (min 4 chars)");
        String fullName = rest(args, 3, "Full name");
        console.call("AUTH_REGISTER", Console.payload()
                        .put("username", username).put("password", password).put("fullName", fullName))
                .ifPresent(r -> console.print("[CLIENT] Account created. Use 'login' to sign in."));
    }

    private void login(String[] args) throws IOException {
        String username = console.argument(args, 1, "Username");
        String password = console.argument(args, 2, "Password");
        console.call("AUTH_LOGIN", Console.payload().put("username", username).put("password", password))
                .ifPresent(r -> {
                    JsonNode p = r.payload();
                    state.setUser(p.path("userId").asLong(), p.path("username").asText(),
                            p.path("fullName").asText());
                    console.connection().setAuthenticated(true);
                });
    }

    private void logout(String[] args) throws IOException {
        console.call("AUTH_LOGOUT", Console.payload()).ifPresent(r -> {
            state.clear();
            console.connection().setAuthenticated(false);
        });
    }

    private void ping(String[] args) throws IOException {
        console.call("HEARTBEAT_PING", Console.payload().put("timestamp", System.currentTimeMillis()));
    }

    private void info(String[] args) throws IOException {
        console.call("ACCOUNT_INFO", Console.payload()).ifPresent(r -> {
            JsonNode p = r.payload();
            console.print("  id=" + p.path("userId").asLong() + "  username=" + p.path("username").asText()
                    + "  fullName=" + p.path("fullName").asText()
                    + "  created=" + Format.time(p.path("createdAt").asLong()));
        });
    }

    private void rename(String[] args) throws IOException {
        console.call("ACCOUNT_UPDATE", Console.payload().put("fullName", rest(args, 1, "Full name")));
    }

    private void password(String[] args) throws IOException {
        String oldPassword = console.argument(args, 1, "Old password");
        String newPassword = console.argument(args, 2, "New password");
        console.call("ACCOUNT_CHANGE_PASSWORD", Console.payload()
                .put("oldPassword", oldPassword).put("newPassword", newPassword));
    }

    private String rest(String[] args, int from, String label) throws IOException {
        return from < args.length
                ? String.join(" ", Arrays.copyOfRange(args, from, args.length))
                : console.argument(args, from, label);
    }
}
