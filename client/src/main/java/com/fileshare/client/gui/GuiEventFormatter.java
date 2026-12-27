package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fileshare.client.net.JsonCodec;


/**
 * Renders protocol push events into the exact notification strings used by the
 * console TUI (ClientTui.processIncomingEvent), so both front-ends surface the
 * same information for every server event.
 */
final class GuiEventFormatter {

    private GuiEventFormatter() {
    }

    /**
     * @return the human-readable message, or {@code null} when the event name is
     * blank and should be ignored.
     */
    static String format(String eventName, JsonNode rawPayload) {
        if (eventName == null || eventName.isBlank()) {
            return null;
        }
        JsonNode p = rawPayload != null ? rawPayload : JsonCodec.newObject();

        return switch (eventName) {
            case "JOIN_REQUESTED" -> String.format(
                    "[NOTIFICATION] New join request #%d for group #%d (%s) from %s: \"%s\"",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("applicantUsername").asText(),
                    p.path("message").asText(""));
            case "JOIN_CANCELLED" -> String.format(
                    "[NOTIFICATION] Join request #%d for group #%d (%s) was cancelled by %s.",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("applicantUsername").asText());
            case "JOIN_ACCEPTED" -> String.format(
                    "[NOTIFICATION] Your join request #%d for group #%d (%s) was ACCEPTED!",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText());
            case "JOIN_REJECTED" -> String.format(
                    "[NOTIFICATION] Your join request #%d for group #%d (%s) was REJECTED.",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText());
            case "INVITE_RECEIVED" -> String.format(
                    "[NOTIFICATION] New invite #%d for group #%d (%s) from %s: \"%s\"",
                    p.path("inviteId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("inviterUsername").asText(),
                    p.path("message").asText(""));
            case "INVITE_ACCEPTED" -> String.format(
                    "[NOTIFICATION] Invite #%d for group #%d (%s) was ACCEPTED by %s.",
                    p.path("inviteId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("inviteeUsername").asText());
            case "INVITE_REJECTED" -> String.format(
                    "[NOTIFICATION] Invite #%d for group #%d (%s) was REJECTED by %s.",
                    p.path("inviteId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("inviteeUsername").asText());
            case "INVITE_CANCELLED" -> String.format(
                    "[NOTIFICATION] Invite #%d for group #%d (%s) was cancelled.",
                    p.path("inviteId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText());
            case "GROUP_MEMBER_JOINED" -> String.format(
                    "[NOTIFICATION] User %s joined group #%d (%s) (approved by %s).",
                    p.path("username").asText(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("byUser").asText());
            case "GROUP_MEMBER_LEFT" -> String.format(
                    "[NOTIFICATION] User %s left group #%d (%s).",
                    p.path("username").asText(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText());
            case "GROUP_MEMBER_REMOVED" -> String.format(
                    "[NOTIFICATION] User %s was removed from group #%d (%s) by %s.",
                    p.path("username").asText(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("byUser").asText());
            case "GROUP_ADMIN_TRANSFERRED" -> String.format(
                    "[NOTIFICATION] Group #%d (%s) admin transferred to %s (id=%d).",
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("newAdminUsername").asText(),
                    p.path("newAdminUserId").asLong());
            case "GROUP_UPDATED" -> String.format(
                    "[NOTIFICATION] Group #%d updated to '%s' by %s.",
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("byUser").asText());
            case "GROUP_DELETED" -> String.format(
                    "[NOTIFICATION] Group #%d (%s) was deleted by %s.",
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("byUser").asText());
            case "GROUP_DIR_CREATED" -> String.format(
                    "[NOTIFICATION] Group #%d new folder '%s' created by %s.",
                    p.path("groupId").asLong(),
                    p.path("path").asText(),
                    p.path("byUser").asText());
            case "GROUP_FILE_ADDED" -> String.format(
                    "[NOTIFICATION] Group #%d file '%s' (%d bytes) %s by %s.",
                    p.path("groupId").asLong(),
                    p.path("path").asText(),
                    p.path("size").asLong(),
                    p.path("overwritten").asBoolean(false) ? "overwrote" : "uploaded",
                    p.path("byUser").asText());
            case "GROUP_ENTRY_RENAMED" -> String.format(
                    "[NOTIFICATION] Group #%d %s renamed '%s' -> '%s' by %s.",
                    p.path("groupId").asLong(),
                    kindOf(p),
                    p.path("oldPath").asText(),
                    p.path("newPath").asText(),
                    p.path("byUser").asText());
            case "GROUP_ENTRY_MOVED" -> String.format(
                    "[NOTIFICATION] Group #%d %s moved '%s' -> '%s' by %s.",
                    p.path("groupId").asLong(),
                    kindOf(p),
                    p.path("oldPath").asText(),
                    p.path("newPath").asText(),
                    p.path("byUser").asText());
            case "GROUP_ENTRY_DELETED" -> String.format(
                    "[NOTIFICATION] Group #%d %s '%s' deleted by %s.",
                    p.path("groupId").asLong(),
                    kindOf(p),
                    p.path("path").asText(),
                    p.path("byUser").asText());
            case "GROUP_ENTRY_COPIED" -> String.format(
                    "[NOTIFICATION] Group #%d %s copied '%s' -> '%s' by %s.",
                    p.path("groupId").asLong(),
                    kindOf(p),
                    p.path("srcPath").asText(),
                    p.path("destPath").asText(),
                    p.path("byUser").asText());
            case "TRANSFER_FAILED" -> String.format(
                    "[NOTIFICATION] Transfer failed (%s id=%s): code=%s message=%s",
                    p.path("direction").asText("TRANSFER"),
                    p.path("transferId").asText(""),
                    p.path("code").asText("TRANSFER_FAILED"),
                    p.path("message").asText(""));
            default -> "[EVENT <-] " + eventName + " payload=" + p;
        };
    }

    private static String kindOf(JsonNode p) {
        return p.path("isDir").asBoolean(false) ? "folder" : "file";
    }

    static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
