package com.fileshare.server;

import java.nio.file.Files;

import static com.fileshare.server.TestSupport.check;
import static com.fileshare.server.TestSupport.equal;
import static com.fileshare.server.TestSupport.json;
import static com.fileshare.server.TestSupport.test;

/**
 * Account management and the activity log.
 */
public final class AccountVerificationRunner {

    private AccountVerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        TestSupport.suite("ACCOUNT", storage -> {
            try (var server = new TestSupport.Server(storage);
                 var guest = server.connect();
                 var alice = server.user("alice")) {
                test("account commands need login", () -> {
                    guest.fails("UNAUTHENTICATED", "ACCOUNT_INFO", json());
                    guest.fails("UNAUTHENTICATED", "ACCOUNT_UPDATE", json("fullName", "x"));
                });
                test("ACCOUNT_INFO and ACCOUNT_UPDATE", () -> {
                    equal("alice", alice.ok("ACCOUNT_INFO", json()).get("username").asText(), "username");
                    alice.fails("BAD_REQUEST", "ACCOUNT_UPDATE", json("fullName", "  "));
                    alice.fails("BAD_REQUEST", "ACCOUNT_UPDATE", json("fullName", 5));
                    alice.ok("ACCOUNT_UPDATE", json("fullName", "Alice Tran"));
                    equal("Alice Tran", alice.ok("ACCOUNT_INFO", json()).get("fullName").asText(), "fullName");
                });
                test("ACCOUNT_CHANGE_PASSWORD", () -> {
                    alice.fails("INVALID_CREDENTIALS", "ACCOUNT_CHANGE_PASSWORD",
                            json("oldPassword", "wrong", "newPassword", "secret99"));
                    alice.fails("BAD_REQUEST", "ACCOUNT_CHANGE_PASSWORD",
                            json("oldPassword", "pass1234", "newPassword", "1"));
                    alice.ok("ACCOUNT_CHANGE_PASSWORD", json("oldPassword", "pass1234", "newPassword", "secret99"));
                    alice.ok("AUTH_LOGOUT", json());
                    alice.fails("INVALID_CREDENTIALS", "AUTH_LOGIN",
                            json("username", "alice", "password", "pass1234"));
                    alice.ok("AUTH_LOGIN", json("username", "alice", "password", "secret99"));
                });
                test("changes survive a server restart", () -> {
                    try (var restarted = new TestSupport.Server(storage); var again = restarted.connect()) {
                        again.ok("AUTH_LOGIN", json("username", "alice", "password", "secret99"));
                        equal("Alice Tran", again.ok("ACCOUNT_INFO", json()).get("fullName").asText(), "fullName");
                    }
                });
                test("activity log records actions without passwords", () -> {
                    String log = Files.readString(server.router.activity().file());
                    check(log.contains("\tguest\tCONNECT\tOK\t"), "connection entry");
                    check(log.contains("\talice\tACCOUNT_UPDATE\tOK\t"), "success entry");
                    check(log.contains("\talice\tACCOUNT_CHANGE_PASSWORD\tINVALID_CREDENTIALS\t"), "failure entry");
                    check(!log.contains("pass1234") && !log.contains("secret99"), "password leaked into log");
                });
            }
        });
    }
}
