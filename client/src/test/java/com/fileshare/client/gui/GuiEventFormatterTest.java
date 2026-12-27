package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fileshare.client.net.JsonCodec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The GUI notification feed must present exactly the same event text as the TUI
 * (see ClientTui.processIncomingEvent) so users switching front-ends never lose
 * information. A changed format string, argument order, or default value here is
 * a parity break and must fail this table.
 */
class GuiEventFormatterTest {

    private static JsonNode payload(String json) {
        try {
            return JsonCodec.mapper().readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void formatsJoinRequestLifecycleEventsExactlyLikeTui() {
        assertEquals(
                "[NOTIFICATION] New join request #7 for group #3 (Gamma) from bob: \"let me in\"",
                GuiEventFormatter.format("JOIN_REQUESTED", payload(
                        "{\"joinRequestId\":7,\"groupId\":3,\"groupName\":\"Gamma\","
                                + "\"applicantUsername\":\"bob\",\"message\":\"let me in\"}")));
        assertEquals(
                "[NOTIFICATION] Join request #7 for group #3 (Gamma) was cancelled by bob.",
                GuiEventFormatter.format("JOIN_CANCELLED", payload(
                        "{\"joinRequestId\":7,\"groupId\":3,\"groupName\":\"Gamma\","
                                + "\"applicantUsername\":\"bob\"}")));
        assertEquals(
                "[NOTIFICATION] Your join request #7 for group #3 (Gamma) was ACCEPTED!",
                GuiEventFormatter.format("JOIN_ACCEPTED", payload(
                        "{\"joinRequestId\":7,\"groupId\":3,\"groupName\":\"Gamma\"}")));
        assertEquals(
                "[NOTIFICATION] Your join request #7 for group #3 (Gamma) was REJECTED.",
                GuiEventFormatter.format("JOIN_REJECTED", payload(
                        "{\"joinRequestId\":7,\"groupId\":3,\"groupName\":\"Gamma\"}")));
    }

    @Test
    void formatsInviteLifecycleEventsExactlyLikeTui() {
        assertEquals(
                "[NOTIFICATION] New invite #9 for group #3 (Gamma) from bob: \"welcome\"",
                GuiEventFormatter.format("INVITE_RECEIVED", payload(
                        "{\"inviteId\":9,\"groupId\":3,\"groupName\":\"Gamma\","
                                + "\"inviterUsername\":\"bob\",\"message\":\"welcome\"}")));
        assertEquals(
                "[NOTIFICATION] Invite #9 for group #3 (Gamma) was ACCEPTED by carol.",
                GuiEventFormatter.format("INVITE_ACCEPTED", payload(
                        "{\"inviteId\":9,\"groupId\":3,\"groupName\":\"Gamma\","
                                + "\"inviteeUsername\":\"carol\"}")));
        assertEquals(
                "[NOTIFICATION] Invite #9 for group #3 (Gamma) was REJECTED by carol.",
                GuiEventFormatter.format("INVITE_REJECTED", payload(
                        "{\"inviteId\":9,\"groupId\":3,\"groupName\":\"Gamma\","
                                + "\"inviteeUsername\":\"carol\"}")));
        assertEquals(
                "[NOTIFICATION] Invite #9 for group #3 (Gamma) was cancelled.",
                GuiEventFormatter.format("INVITE_CANCELLED", payload(
                        "{\"inviteId\":9,\"groupId\":3,\"groupName\":\"Gamma\"}")));
    }

    @Test
    void formatsGroupMembershipEventsExactlyLikeTui() {
        assertEquals(
                "[NOTIFICATION] User carol joined group #3 (Gamma) (approved by alice).",
                GuiEventFormatter.format("GROUP_MEMBER_JOINED", payload(
                        "{\"username\":\"carol\",\"groupId\":3,\"groupName\":\"Gamma\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] User carol left group #3 (Gamma).",
                GuiEventFormatter.format("GROUP_MEMBER_LEFT", payload(
                        "{\"username\":\"carol\",\"groupId\":3,\"groupName\":\"Gamma\"}")));
        assertEquals(
                "[NOTIFICATION] User carol was removed from group #3 (Gamma) by alice.",
                GuiEventFormatter.format("GROUP_MEMBER_REMOVED", payload(
                        "{\"username\":\"carol\",\"groupId\":3,\"groupName\":\"Gamma\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 (Gamma) admin transferred to carol (id=12).",
                GuiEventFormatter.format("GROUP_ADMIN_TRANSFERRED", payload(
                        "{\"groupId\":3,\"groupName\":\"Gamma\",\"newAdminUsername\":\"carol\","
                                + "\"newAdminUserId\":12}")));
        assertEquals(
                "[NOTIFICATION] Group #3 updated to 'Gamma Renamed' by alice.",
                GuiEventFormatter.format("GROUP_UPDATED", payload(
                        "{\"groupId\":3,\"groupName\":\"Gamma Renamed\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 (Gamma) was deleted by alice.",
                GuiEventFormatter.format("GROUP_DELETED", payload(
                        "{\"groupId\":3,\"groupName\":\"Gamma\",\"byUser\":\"alice\"}")));
    }

    @Test
    void formatsDirectoryAndEntryEventsExactlyLikeTui() {
        assertEquals(
                "[NOTIFICATION] Group #3 new folder '/reports' created by alice.",
                GuiEventFormatter.format("GROUP_DIR_CREATED", payload(
                        "{\"groupId\":3,\"path\":\"/reports\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 file '/a.txt' (42 bytes) uploaded by alice.",
                GuiEventFormatter.format("GROUP_FILE_ADDED", payload(
                        "{\"groupId\":3,\"path\":\"/a.txt\",\"size\":42,\"overwritten\":false,\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 file '/a.txt' (42 bytes) overwrote by alice.",
                GuiEventFormatter.format("GROUP_FILE_ADDED", payload(
                        "{\"groupId\":3,\"path\":\"/a.txt\",\"size\":42,\"overwritten\":true,\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 file renamed '/old.txt' -> '/new.txt' by alice.",
                GuiEventFormatter.format("GROUP_ENTRY_RENAMED", payload(
                        "{\"groupId\":3,\"isDir\":false,\"oldPath\":\"/old.txt\","
                                + "\"newPath\":\"/new.txt\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 folder moved '/old' -> '/archive/old' by alice.",
                GuiEventFormatter.format("GROUP_ENTRY_MOVED", payload(
                        "{\"groupId\":3,\"isDir\":true,\"oldPath\":\"/old\","
                                + "\"newPath\":\"/archive/old\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 file '/old.txt' deleted by alice.",
                GuiEventFormatter.format("GROUP_ENTRY_DELETED", payload(
                        "{\"groupId\":3,\"isDir\":false,\"path\":\"/old.txt\",\"byUser\":\"alice\"}")));
        assertEquals(
                "[NOTIFICATION] Group #3 folder copied '/src' -> '/dst' by alice.",
                GuiEventFormatter.format("GROUP_ENTRY_COPIED", payload(
                        "{\"groupId\":3,\"isDir\":true,\"srcPath\":\"/src\","
                                + "\"destPath\":\"/dst\",\"byUser\":\"alice\"}")));
    }

    @Test
    void formatsTransferFailureUnknownAndBlankEventsLikeTui() {
        assertEquals(
                "[NOTIFICATION] Transfer failed (DOWNLOAD id=tid-1): code=HASH_MISMATCH message=bad hash",
                GuiEventFormatter.format("TRANSFER_FAILED", payload(
                        "{\"direction\":\"DOWNLOAD\",\"transferId\":\"tid-1\","
                                + "\"code\":\"HASH_MISMATCH\",\"message\":\"bad hash\"}")));
        assertEquals(
                "[NOTIFICATION] Transfer failed (TRANSFER id=): code=TRANSFER_FAILED message=x",
                GuiEventFormatter.format("TRANSFER_FAILED", payload("{\"message\":\"x\"}")));
        assertEquals(
                "[EVENT <-] WEIRD_EVENT payload={\"k\":1}",
                GuiEventFormatter.format("WEIRD_EVENT", payload("{\"k\":1}")));
        assertEquals(
                "[EVENT <-] WEIRD_EVENT payload={}",
                GuiEventFormatter.format("WEIRD_EVENT", null));
        assertNull(GuiEventFormatter.format(null, payload("{}")));
        assertNull(GuiEventFormatter.format("  ", payload("{}")));
    }
}
