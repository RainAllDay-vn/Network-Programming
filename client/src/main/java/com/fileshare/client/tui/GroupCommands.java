package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fileshare.client.net.Envelope;

import java.io.IOException;
import java.util.Arrays;

/**
 * Groups, membership, join requests and invitations.
 */
final class GroupCommands {

    private final Console console;
    private final ClientState state;

    GroupCommands(Console console, ClientState state) {
        this.console = console;
        this.state = state;
    }

    void register(ClientTui tui) {
        tui.section("Groups");
        tui.add("group-create [name] [description]", "Create a group (you become admin)", this::create);
        tui.add("groups", "List all groups", args -> list("ALL"));
        tui.add("mygroups", "List my groups", args -> list("MY_GROUPS"));
        tui.add("use [groupId]", "Select the group to work in", this::use);
        tui.add("members", "List members of the selected group", args -> members());
        tui.add("leave", "Leave the selected group", args -> leave());
        tui.add("kick [userId]", "Admin: remove a member", this::kick);
        tui.add("join [groupId] [message]", "Ask to join a group", this::join);
        tui.add("requests", "Admin: pending join requests", args -> requests());
        tui.add("accept [requestId]", "Admin: accept a join request", args -> review(args, "ACCEPT"));
        tui.add("reject [requestId]", "Admin: reject a join request", args -> review(args, "REJECT"));
        tui.add("invite [username]", "Admin: invite a user", this::invite);
        tui.add("invites", "List invitations sent to me", args -> invites());
        tui.add("invite-accept [inviteId]", "Accept an invitation", args -> answer(args, "ACCEPT"));
        tui.add("invite-reject [inviteId]", "Reject an invitation", args -> answer(args, "REJECT"));
    }

    private void create(String[] args) throws IOException {
        String name = console.argument(args, 1, "Group name");
        String description = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "";
        console.call("GROUP_CREATE", Console.payload().put("groupName", name).put("description", description))
                .ifPresent(r -> {
                    state.enterGroup(r.payload().path("groupId").asLong());
                    console.print("  created group #" + state.groupId() + ", now selected");
                });
    }

    private void list(String filter) throws IOException {
        console.call("GROUP_LIST", Console.payload().put("filter", filter)).ifPresent(r -> {
            console.print(String.format("  %-6s %-30s %-8s %s", "ID", "NAME", "ROLE", "ADMIN"));
            for (JsonNode g : r.payload().path("groups")) {
                console.print(String.format("  %-6d %-30s %-8s %s", g.path("groupId").asLong(),
                        g.path("name").asText(), g.path("role").asText(), g.path("adminName").asText()));
            }
            total(r);
        });
    }

    private void use(String[] args) throws IOException {
        long id = console.number(args, 1, "Group id");
        // Listing members proves the caller belongs to the group before selecting it.
        console.call("GROUP_MEMBERS", Console.payload().put("groupId", id).put("limit", 1))
                .ifPresent(r -> state.enterGroup(id));
    }

    private void members() throws IOException {
        console.call("GROUP_MEMBERS", Console.payload().put("groupId", selected())).ifPresent(r -> {
            console.print(String.format("  %-6s %-32s %s", "ID", "USERNAME", "ROLE"));
            for (JsonNode m : r.payload().path("members")) {
                console.print(String.format("  %-6d %-32s %s", m.path("userId").asLong(),
                        m.path("username").asText(), m.path("role").asText()));
            }
            total(r);
        });
    }

    private void leave() throws IOException {
        console.call("GROUP_LEAVE", Console.payload().put("groupId", selected()))
                .ifPresent(r -> state.enterGroup(0));
    }

    private void kick(String[] args) throws IOException {
        long group = selected();
        console.call("GROUP_KICK", Console.payload()
                .put("groupId", group).put("userId", console.number(args, 1, "User id")));
    }

    private void join(String[] args) throws IOException {
        long id = console.number(args, 1, "Group id");
        String message = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "";
        console.call("GROUP_JOIN_REQ", Console.payload().put("groupId", id).put("message", message))
                .ifPresent(r -> console.print("  request #" + r.payload().path("joinRequestId").asLong()
                        + " is waiting for the admin"));
    }

    private void requests() throws IOException {
        console.call("GROUP_JOIN_LIST", Console.payload().put("groupId", selected())).ifPresent(r -> {
            for (JsonNode q : r.payload().path("requests")) {
                console.print("  request #" + q.path("joinRequestId").asLong() + " from "
                        + q.path("username").asText() + ": " + q.path("message").asText());
            }
            total(r);
        });
    }

    private void review(String[] args, String decision) throws IOException {
        console.call("GROUP_JOIN_REVIEW", Console.payload()
                .put("joinRequestId", console.number(args, 1, "Request id")).put("decision", decision));
    }

    private void invite(String[] args) throws IOException {
        long group = selected();
        console.call("GROUP_INVITE", Console.payload()
                .put("groupId", group).put("username", console.argument(args, 1, "Username")));
    }

    private void invites() throws IOException {
        console.call("GROUP_INVITE_LIST", Console.payload()).ifPresent(r -> {
            for (JsonNode i : r.payload().path("invites")) {
                console.print("  invite #" + i.path("inviteId").asLong() + " to group #"
                        + i.path("groupId").asLong() + " " + i.path("groupName").asText()
                        + " from " + i.path("invitedBy").asText());
            }
            total(r);
        });
    }

    private void answer(String[] args, String decision) throws IOException {
        console.call("GROUP_INVITE_REVIEW", Console.payload()
                .put("inviteId", console.number(args, 1, "Invite id")).put("decision", decision));
    }

    private long selected() {
        if (state.groupId() == 0) {
            throw new IllegalArgumentException("No group selected. Run 'use <groupId>' first.");
        }
        return state.groupId();
    }

    private void total(Envelope response) {
        console.print("  total: " + response.payload().path("total").asInt());
    }
}
