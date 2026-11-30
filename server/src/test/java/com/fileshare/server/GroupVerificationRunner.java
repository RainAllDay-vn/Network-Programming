package com.fileshare.server;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;

import static com.fileshare.server.TestSupport.check;
import static com.fileshare.server.TestSupport.equal;
import static com.fileshare.server.TestSupport.json;
import static com.fileshare.server.TestSupport.test;

/**
 * Groups, membership, join requests, invitations, permissions and push events.
 */
public final class GroupVerificationRunner {

    private GroupVerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        TestSupport.suite("GROUP", storage -> {
            try (var server = new TestSupport.Server(storage);
                 var alice = server.user("alice");
                 var bob = server.user("bob");
                 var carol = server.user("carol")) {
                test("create a group and list names", () -> {
                    JsonNode created = alice.ok("GROUP_CREATE", json("groupName", "Net Team", "description", "IT4062E"));
                    equal(1L, created.get("groupId").asLong(), "groupId");
                    equal("ADMIN", created.get("role").asText(), "creator role");
                    check(Files.isDirectory(storage.resolve("groups/1")), "group folder");
                    bob.fails("GROUP_NAME_TAKEN", "GROUP_CREATE", json("groupName", "net team"));
                    JsonNode all = bob.ok("GROUP_LIST", json("filter", "ALL"));
                    equal("NONE", all.at("/groups/0/role").asText(), "role of outsider");
                    equal("alice", all.at("/groups/0/adminName").asText(), "admin name");
                    equal(0, bob.ok("GROUP_LIST", json("filter", "MY_GROUPS")).get("total").asInt(), "bob groups");
                    bob.fails("BAD_REQUEST", "GROUP_LIST", json("filter", "SOME"));
                    bob.fails("BAD_REQUEST", "GROUP_LIST", json("filter", "ALL", "limit", 501));
                });
                test("outsiders are refused", () -> {
                    bob.fails("FORBIDDEN_NOT_MEMBER", "GROUP_MEMBERS", json("groupId", 1));
                    bob.fails("FORBIDDEN_NOT_MEMBER", "GROUP_LEAVE", json("groupId", 1));
                    bob.fails("FORBIDDEN_NOT_ADMIN", "GROUP_JOIN_LIST", json("groupId", 1));
                    bob.fails("GROUP_NOT_FOUND", "GROUP_MEMBERS", json("groupId", 99));
                });
                test("join request, notification and approval", () -> {
                    long id = bob.ok("GROUP_JOIN_REQ", json("groupId", 1, "message", "hi")).get("joinRequestId").asLong();
                    equal("bob", alice.event("JOIN_REQUESTED").get("username").asText(), "applicant");
                    bob.fails("REQUEST_ALREADY_PENDING", "GROUP_JOIN_REQ", json("groupId", 1));
                    equal("hi", alice.ok("GROUP_JOIN_LIST", json("groupId", 1)).at("/requests/0/message").asText(), "message");
                    bob.fails("FORBIDDEN_NOT_ADMIN", "GROUP_JOIN_REVIEW", json("joinRequestId", id, "decision", "ACCEPT"));
                    alice.fails("REQUEST_NOT_FOUND", "GROUP_JOIN_REVIEW", json("joinRequestId", 99, "decision", "ACCEPT"));
                    alice.ok("GROUP_JOIN_REVIEW", json("joinRequestId", id, "decision", "ACCEPT"));
                    equal(1L, bob.event("JOIN_ACCEPTED").get("groupId").asLong(), "accepted group");
                    alice.fails("REQUEST_ALREADY_RESOLVED", "GROUP_JOIN_REVIEW", json("joinRequestId", id, "decision", "REJECT"));
                    bob.fails("ALREADY_MEMBER", "GROUP_JOIN_REQ", json("groupId", 1));
                    equal(2, bob.ok("GROUP_MEMBERS", json("groupId", 1)).get("total").asInt(), "members");
                });
                test("rejected request", () -> {
                    long id = carol.ok("GROUP_JOIN_REQ", json("groupId", 1)).get("joinRequestId").asLong();
                    alice.ok("GROUP_JOIN_REVIEW", json("joinRequestId", id, "decision", "REJECT"));
                    carol.event("JOIN_REJECTED");
                    carol.fails("FORBIDDEN_NOT_MEMBER", "GROUP_MEMBERS", json("groupId", 1));
                });
                test("invitation and acceptance", () -> {
                    bob.fails("FORBIDDEN_NOT_ADMIN", "GROUP_INVITE", json("groupId", 1, "username", "carol"));
                    alice.fails("USER_NOT_FOUND", "GROUP_INVITE", json("groupId", 1, "username", "nobody"));
                    alice.fails("ALREADY_MEMBER", "GROUP_INVITE", json("groupId", 1, "username", "bob"));
                    long id = alice.ok("GROUP_INVITE", json("groupId", 1, "username", "carol")).get("inviteId").asLong();
                    equal("alice", carol.event("INVITED").get("invitedBy").asText(), "inviter");
                    alice.fails("INVITE_ALREADY_PENDING", "GROUP_INVITE", json("groupId", 1, "username", "carol"));
                    equal("Net Team", carol.ok("GROUP_INVITE_LIST", json()).at("/invites/0/groupName").asText(), "group");
                    bob.fails("INVITE_NOT_FOUND", "GROUP_INVITE_REVIEW", json("inviteId", id, "decision", "ACCEPT"));
                    carol.ok("GROUP_INVITE_REVIEW", json("inviteId", id, "decision", "ACCEPT"));
                    equal("ACCEPTED", alice.event("INVITE_ANSWERED").get("status").asText(), "answer");
                    carol.fails("INVITE_ALREADY_RESOLVED", "GROUP_INVITE_REVIEW", json("inviteId", id, "decision", "ACCEPT"));
                });
                test("leave and remove members", () -> {
                    alice.fails("ADMIN_CANNOT_LEAVE", "GROUP_LEAVE", json("groupId", 1));
                    long bobId = bob.ok("ACCOUNT_INFO", json()).get("userId").asLong();
                    long aliceId = alice.ok("ACCOUNT_INFO", json()).get("userId").asLong();
                    carol.fails("FORBIDDEN_NOT_ADMIN", "GROUP_KICK", json("groupId", 1, "userId", bobId));
                    alice.fails("CANNOT_KICK_ADMIN", "GROUP_KICK", json("groupId", 1, "userId", aliceId));
                    alice.fails("MEMBER_NOT_FOUND", "GROUP_KICK", json("groupId", 1, "userId", 999));
                    alice.ok("GROUP_KICK", json("groupId", 1, "userId", bobId));
                    bob.event("MEMBER_REMOVED");
                    bob.fails("FORBIDDEN_NOT_MEMBER", "GROUP_MEMBERS", json("groupId", 1));
                    carol.ok("GROUP_LEAVE", json("groupId", 1));
                    equal("carol", alice.event("MEMBER_LEFT").get("username").asText(), "who left");
                    equal(1, alice.ok("GROUP_MEMBERS", json("groupId", 1)).get("total").asInt(), "only admin");
                });
                test("groups survive a restart and ids are not reused", () -> {
                    try (var restarted = new TestSupport.Server(storage); var again = restarted.connect()) {
                        again.ok("AUTH_LOGIN", json("username", "alice", "password", "pass1234"));
                        equal("Net Team", again.ok("GROUP_LIST", json("filter", "MY_GROUPS")).at("/groups/0/name").asText(), "name");
                        equal(2L, again.ok("GROUP_CREATE", json("groupName", "Second")).get("groupId").asLong(), "next id");
                    }
                });
            }
        });
    }
}
