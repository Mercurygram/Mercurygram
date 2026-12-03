package it.belloworld.mercurygram;

import android.text.TextUtils;

import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Set;

/**
 * Supplies the chats the folder badge recount needs from memory.
 *
 * MessagesStorage.calcUnreadCounters used to read and deserialise every chat
 * with unread messages from the chats table on each run, about 900 rows on a
 * large account, holding the storage queue for up to several seconds. The
 * recount only reads flags that MessagesController already keeps for every
 * loaded chat, so take those and leave only the missing ones to the database.
 * Min chats lack some of those flags and still come from the database.
 */
public final class MgUnreadCounterChats {

    private MgUnreadCounterChats() {
    }

    /**
     * Adds the in-memory chat of each id to out and returns the ids without
     * one, comma separated, or an empty string when none are missing.
     */
    public static String takeFromMemory(MessagesController mc, Set<Long> ids, ArrayList<TLRPC.Chat> out) {
        ArrayList<Long> missing = new ArrayList<>();
        for (Long id : ids) {
            TLRPC.Chat chat = mc.getChat(id);
            if (chat != null && !chat.min) {
                out.add(chat);
            } else {
                missing.add(id);
            }
        }
        return TextUtils.join(",", missing);
    }
}
