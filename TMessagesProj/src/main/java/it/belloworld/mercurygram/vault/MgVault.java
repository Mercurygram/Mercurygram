package it.belloworld.mercurygram.vault;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.TextUtils;
import android.util.Base64;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The encrypted vault: a private broadcast channel created by this account
 * whose message texts are AES-256-GCM ciphertext under a key derived from a
 * passphrase (see {@link MgVaultCrypto} and MercurygramVault.md). The channel
 * id and the derived key live in the account config, the key wrapped by a key
 * of the Android Keystore, so the passphrase is typed once per device.
 *
 * <p>Everything that goes out to the vault is ciphertext: text sends and edits
 * are encrypted right before the request and every other kind of send is
 * refused. The plaintext lives only in memory, in
 * {@link MessageObject#mgVaultText}; {@code messageOwner} keeps the
 * ciphertext, so the local database never holds a note in the clear.
 */
public final class MgVault {

    public static final String TITLE = "Mercurygram Vault";
    private static final String KEYSTORE_ALIAS = "MercurygramVaultKey";
    private static final int DIALOGS_PER_PAGE = 100;
    // Ten thousand dialogs in each list is far past any real account, and a
    // bound keeps a misbehaving server from paging us forever.
    private static final int MAX_DIALOG_PAGES = 100;

    private static final byte[][] keys = new byte[UserConfig.MAX_ACCOUNT_COUNT][];
    private static final boolean[] keysLoaded = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    // Ciphertexts this device is sending right now: the only texts that pass
    // interceptSend() unencrypted, on their way to the request.
    private static final Set<String> outgoing = ConcurrentHashMap.newKeySet();

    private MgVault() {
    }

    public interface FindCallback {
        /** chatId 0 when the account has no vault. */
        void run(long chatId);
    }

    public interface ResultCallback {
        void run(boolean ok);
    }

    // ---- State ----

    public static long channelId(int account) {
        return UserConfig.getInstance(account).mg.vaultChannelId;
    }

    public static boolean isVaultDialog(int account, long dialogId) {
        long channel = channelId(account);
        return channel != 0 && dialogId == -channel;
    }

    /** For checks that only have the chat: channel ids are global, so any account's vault counts. */
    public static boolean isVaultChat(TLGen_Chat chat) {
        if (chat == null || chat.id == 0) {
            return false;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).mg.vaultChannelId == chat.id) {
                return true;
            }
        }
        return false;
    }

    public static boolean isUnlocked(int account) {
        return channelId(account) != 0 && key(account) != null;
    }

    private static synchronized byte[] key(int account) {
        if (!keysLoaded[account]) {
            keysLoaded[account] = true;
            keys[account] = unwrap(UserConfig.getInstance(account).mg.vaultKey);
        }
        return keys[account];
    }

    private static synchronized void remember(int account, long channel, byte[] key) {
        UserConfig config = UserConfig.getInstance(account);
        config.mg.vaultChannelId = channel;
        config.mg.vaultKey = key != null ? wrap(key) : "";
        keys[account] = key;
        keysLoaded[account] = true;
        config.saveConfig(false);
    }

    public static void lock(int account) {
        remember(account, channelId(account), null);
        refreshDialogPreview(account);
    }

    // ---- Keystore ----

    private static SecretKey keystoreKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!keyStore.containsAlias(KEYSTORE_ALIAS)) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
            generator.generateKey();
        }
        return (SecretKey) keyStore.getKey(KEYSTORE_ALIAS, null);
    }

    private static String wrap(byte[] key) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keystoreKey());
            byte[] iv = cipher.getIV();
            byte[] body = cipher.doFinal(key);
            byte[] result = new byte[1 + iv.length + body.length];
            result[0] = (byte) iv.length;
            System.arraycopy(iv, 0, result, 1, iv.length);
            System.arraycopy(body, 0, result, 1 + iv.length, body.length);
            return Base64.encodeToString(result, Base64.NO_WRAP);
        } catch (Exception e) {
            // Without the Keystore the key is not kept: the vault asks again.
            FileLog.e(e);
            return "";
        }
    }

    private static byte[] unwrap(String wrapped) {
        if (TextUtils.isEmpty(wrapped)) {
            return null;
        }
        try {
            byte[] raw = Base64.decode(wrapped, Base64.NO_WRAP);
            int ivLength = raw[0] & 0xff;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), new GCMParameterSpec(128, raw, 1, ivLength));
            byte[] key = cipher.doFinal(raw, 1 + ivLength, raw.length - 1 - ivLength);
            return key.length == MgVaultCrypto.KEY_SIZE ? key : null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    // ---- Display ----

    /** MessageObject constructor hook: fills mgVaultText for a vault note, the plaintext or a placeholder. */
    public static void decrypt(MessageObject object) {
        TLRPC.Message message = object.messageOwner;
        if (message == null
            || !MgVaultCrypto.isVaultMessage(message.message)
            || !isVaultDialog(object.currentAccount, object.getDialogId())) {
            object.mgVaultText = null;
            object.mgVaultEntities = null;
            return;
        }
        byte[] key = key(object.currentAccount);
        MgVaultCrypto.Note note = key != null ? MgVaultCrypto.decryptNote(key, message.message) : null;
        if (note != null) {
            object.mgVaultText = note.text;
            object.mgVaultEntities = toTL(note.entities);
        } else {
            object.mgVaultText = LocaleController.getString(R.string.MercurygramVaultLockedNote);
            object.mgVaultEntities = new ArrayList<>();
        }
    }

    /** The text to show for a message: the vault note when it is one. */
    public static CharSequence text(MessageObject object) {
        return object.mgVaultText != null ? object.mgVaultText : object.messageOwner.message;
    }

    /** Renders a loaded message again after an unlock or a lock. */
    public static void refresh(MessageObject object) {
        if (object == null || object.messageOwner == null || !MgVaultCrypto.isVaultMessage(object.messageOwner.message)) {
            return;
        }
        decrypt(object);
        if (object.mgVaultText != null) {
            object.applyNewText(object.mgVaultText);
        }
    }

    private static void refreshDialogPreview(int account) {
        long channel = channelId(account);
        if (channel == 0) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            MessagesController controller = MessagesController.getInstance(account);
            ArrayList<MessageObject> objects = controller.dialogMessage.get(-channel);
            if (objects != null) {
                for (MessageObject object : objects) {
                    refresh(object);
                }
            }
            org.telegram.messenger.NotificationCenter.getInstance(account).postNotificationName(org.telegram.messenger.NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
        });
    }

    private static ArrayList<TLRPC.MessageEntity> toTL(List<MgVaultCrypto.Entity> entities) {
        ArrayList<TLRPC.MessageEntity> result = new ArrayList<>();
        for (MgVaultCrypto.Entity entity : entities) {
            TLRPC.MessageEntity e;
            switch (entity.type) {
                case "bold": e = new TLRPC.TL_messageEntityBold(); break;
                case "italic": e = new TLRPC.TL_messageEntityItalic(); break;
                case "underline": e = new TLRPC.TL_messageEntityUnderline(); break;
                case "strikethrough": e = new TLRPC.TL_messageEntityStrike(); break;
                case "spoiler": e = new TLRPC.TL_messageEntitySpoiler(); break;
                case "code": e = new TLRPC.TL_messageEntityCode(); break;
                case "pre":
                    e = new TLRPC.TL_messageEntityPre();
                    e.language = entity.language != null ? entity.language : "";
                    break;
                case "text_link":
                    e = new TLRPC.TL_messageEntityTextUrl();
                    e.url = entity.url;
                    break;
                case "text_mention": {
                    TLRPC.TL_messageEntityMentionName mention = new TLRPC.TL_messageEntityMentionName();
                    mention.user_id = entity.userId;
                    e = mention;
                    break;
                }
                case "custom_emoji": {
                    TLRPC.TL_messageEntityCustomEmoji emoji = new TLRPC.TL_messageEntityCustomEmoji();
                    emoji.document_id = entity.customEmojiId;
                    e = emoji;
                    break;
                }
                case "blockquote":
                case "expandable_blockquote": {
                    TLRPC.TL_messageEntityBlockquote quote = new TLRPC.TL_messageEntityBlockquote();
                    quote.collapsed = "expandable_blockquote".equals(entity.type);
                    e = quote;
                    break;
                }
                default:
                    continue;
            }
            e.offset = entity.offset;
            e.length = entity.length;
            result.add(e);
        }
        return result;
    }

    private static MgVaultCrypto.Note toNote(int account, String text, ArrayList<TLRPC.MessageEntity> entities) {
        MgVaultCrypto.Note note = new MgVaultCrypto.Note(text);
        if (entities == null) {
            return note;
        }
        for (TLRPC.MessageEntity e : entities) {
            MgVaultCrypto.Entity entity;
            if (e instanceof TLRPC.TL_messageEntityBold) {
                entity = new MgVaultCrypto.Entity("bold", e.offset, e.length);
            } else if (e instanceof TLRPC.TL_messageEntityItalic) {
                entity = new MgVaultCrypto.Entity("italic", e.offset, e.length);
            } else if (e instanceof TLRPC.TL_messageEntityUnderline) {
                entity = new MgVaultCrypto.Entity("underline", e.offset, e.length);
            } else if (e instanceof TLRPC.TL_messageEntityStrike) {
                entity = new MgVaultCrypto.Entity("strikethrough", e.offset, e.length);
            } else if (e instanceof TLRPC.TL_messageEntitySpoiler) {
                entity = new MgVaultCrypto.Entity("spoiler", e.offset, e.length);
            } else if (e instanceof TLRPC.TL_messageEntityCode) {
                entity = new MgVaultCrypto.Entity("code", e.offset, e.length);
            } else if (e instanceof TLRPC.TL_messageEntityPre) {
                entity = new MgVaultCrypto.Entity("pre", e.offset, e.length);
                entity.language = e.language;
            } else if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                entity = new MgVaultCrypto.Entity("text_link", e.offset, e.length);
                entity.url = e.url;
            } else if (e instanceof TLRPC.TL_messageEntityMentionName) {
                entity = new MgVaultCrypto.Entity("text_mention", e.offset, e.length);
                entity.userId = ((TLRPC.TL_messageEntityMentionName) e).user_id;
            } else if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                TLGen_InputUser user = ((TLRPC.TL_inputMessageEntityMentionName) e).user_id;
                long userId = user instanceof TLGen_InputUser_inputUserSelf
                    ? UserConfig.getInstance(account).getClientUserId()
                    : user != null ? user.user_id : 0;
                if (userId == 0) {
                    continue;
                }
                entity = new MgVaultCrypto.Entity("text_mention", e.offset, e.length);
                entity.userId = userId;
            } else if (e instanceof TLRPC.TL_messageEntityCustomEmoji) {
                entity = new MgVaultCrypto.Entity("custom_emoji", e.offset, e.length);
                entity.customEmojiId = ((TLRPC.TL_messageEntityCustomEmoji) e).document_id;
            } else if (e instanceof TLRPC.TL_messageEntityBlockquote) {
                entity = new MgVaultCrypto.Entity(((TLRPC.TL_messageEntityBlockquote) e).collapsed ? "expandable_blockquote" : "blockquote", e.offset, e.length);
            } else {
                // Links, mentions, hashtags and the like are found again by the reader.
                continue;
            }
            if (entity.offset >= 0 && entity.length > 0 && entity.offset + entity.length <= text.length()) {
                note.entities.add(entity);
            }
        }
        return note;
    }

    private static void toast(int res) {
        AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext, LocaleController.getString(res), Toast.LENGTH_SHORT).show());
    }

    // ---- Send and edit ----

    /**
     * SendMessagesHelper.sendMessage hook. True when the message was handled here:
     * a text for the vault is encrypted and sent again as ciphertext parts, which
     * pass through (false) on their way back in. Anything else is refused.
     */
    public static boolean interceptSend(int account, SendMessagesHelper.SendMessageParams params) {
        if (!isVaultDialog(account, params.peer)) {
            return false;
        }
        if (params.retryMessageObject != null) {
            // A retry resends what the local database holds, our ciphertext.
            MessageObject retry = params.retryMessageObject;
            boolean ours = retry.messageOwner != null
                && MgVaultCrypto.isVaultMessage(retry.messageOwner.message)
                && MessageObject.getMedia(retry.messageOwner) instanceof TLRPC.TL_messageMediaEmpty;
            if (!ours) {
                toast(R.string.MercurygramVaultTextOnly);
            }
            return !ours;
        }
        boolean text = params.message != null
            && params.location == null && params.photo == null && params.document == null
            && params.game == null && params.poll == null && params.todo == null
            && params.invoice == null && params.user == null && params.richMessage == null
            && params.sendingStory == null && params.mediaWebPage == null && params.path == null;
        if (!text) {
            toast(R.string.MercurygramVaultTextOnly);
            return true;
        }
        if (outgoing.remove(params.message)) {
            params.searchLinks = false;
            params.webPage = null;
            params.entities = null;
            params.replyQuote = null;
            return false;
        }
        byte[] key = key(account);
        if (key == null) {
            toast(R.string.MercurygramVaultLockedSend);
            return true;
        }
        String message = params.message.trim();
        if (message.isEmpty()) {
            return true;
        }
        // Trimming moved the start: entities are relative to the original text.
        int shift = params.message.indexOf(message);
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        if (params.entities != null) {
            for (TLRPC.MessageEntity e : params.entities) {
                e.offset -= shift;
                entities.add(e);
            }
        }
        List<String> ciphertexts = new ArrayList<>();
        for (MgVaultCrypto.Note part : MgVaultCrypto.split(toNote(account, message, entities), MgVaultCrypto.PART_BUDGET)) {
            String ciphertext = MgVaultCrypto.encryptNote(key, part, null);
            if (ciphertext == null) {
                return true;
            }
            ciphertexts.add(ciphertext);
        }
        for (String ciphertext : ciphertexts) {
            SendMessagesHelper.SendMessageParams part = SendMessagesHelper.SendMessageParams.of(ciphertext, params.peer);
            part.replyToMsg = params.replyToMsg;
            part.replyToTopMsg = params.replyToTopMsg;
            part.notify = params.notify;
            part.scheduleDate = params.scheduleDate;
            part.scheduleRepeatPeriod = params.scheduleRepeatPeriod;
            part.sendMessageChatArguments = params.sendMessageChatArguments;
            part.quick_reply_shortcut = params.quick_reply_shortcut;
            part.quick_reply_shortcut_id = params.quick_reply_shortcut_id;
            part.searchLinks = false;
            outgoing.add(ciphertext);
            SendMessagesHelper.getInstance(account).sendMessage(part);
        }
        return true;
    }

    /** SendMessagesHelper.editMessage hook: false when the edit must not be sent. */
    public static boolean sealEdit(int account, long dialogId, TLMethod_messages_editMessage req) {
        if (!isVaultDialog(account, dialogId) || req.message == null) {
            return true;
        }
        byte[] key = key(account);
        if (key == null) {
            toast(R.string.MercurygramVaultLockedSend);
            return false;
        }
        MgVaultCrypto.Note note = toNote(account, req.message, req.entities);
        byte[] json = MgVaultCrypto.serializeNote(note);
        if (json == null || json.length > MgVaultCrypto.PART_BUDGET) {
            toast(R.string.MercurygramVaultTooLong);
            return false;
        }
        String ciphertext = MgVaultCrypto.encryptNote(key, note, null);
        if (ciphertext == null) {
            return false;
        }
        req.message = ciphertext;
        req.no_webpage = true;
        req.entities = new ArrayList<>();
        req.flags &= ~8;
        return true;
    }

    /** Composer hook, before the field is cleared: true, with a toast, while the vault is locked. */
    public static boolean refusesLockedSend(int account, long dialogId) {
        if (!isVaultDialog(account, dialogId) || key(account) != null) {
            return false;
        }
        toast(R.string.MercurygramVaultLockedSend);
        return true;
    }

    /** For send paths that carry no text (media edits, forwards): true, with a toast, in the vault. */
    public static boolean refuses(int account, long dialogId) {
        if (!isVaultDialog(account, dialogId)) {
            return false;
        }
        toast(R.string.MercurygramVaultTextOnly);
        return true;
    }

    /** ChatObject.canUserDoAction hook: in the vault only text may be sent. */
    public static boolean forbidsAction(TLGen_Chat chat, int action) {
        switch (action) {
            case org.telegram.messenger.ChatObject.ACTION_SEND_MEDIA:
            case org.telegram.messenger.ChatObject.ACTION_SEND_STICKERS:
            case org.telegram.messenger.ChatObject.ACTION_SEND_GIFS:
            case org.telegram.messenger.ChatObject.ACTION_SEND_GAMES:
            case org.telegram.messenger.ChatObject.ACTION_SEND_INLINE:
            case org.telegram.messenger.ChatObject.ACTION_EMBED_LINKS:
            case org.telegram.messenger.ChatObject.ACTION_SEND_POLLS:
            case org.telegram.messenger.ChatObject.ACTION_SEND_PHOTO:
            case org.telegram.messenger.ChatObject.ACTION_SEND_VIDEO:
            case org.telegram.messenger.ChatObject.ACTION_SEND_MUSIC:
            case org.telegram.messenger.ChatObject.ACTION_SEND_DOCUMENTS:
            case org.telegram.messenger.ChatObject.ACTION_SEND_VOICE:
            case org.telegram.messenger.ChatObject.ACTION_SEND_ROUND:
                return isVaultChat(chat);
            default:
                return false;
        }
    }

    // ---- Discovery, create, unlock ----

    private static boolean isCandidate(TLGen_Chat chat) {
        return chat instanceof TLGen_Chat_channel && chat.broadcast && chat.creator && !chat.left && TITLE.equals(chat.title);
    }

    private interface HeaderCallback {
        /** header null: the channel is not (or no longer) a vault. */
        void run(MgVaultCrypto.Header header, boolean failed);
    }

    /** The header in the channel's about field, read fresh from the server. */
    private static void requestHeader(int account, long chatId, HeaderCallback callback) {
        MessagesController controller = MessagesController.getInstance(account);
        TLGen_InputChannel input = controller.getInputChannel(chatId);
        if (input == null || input instanceof TLGen_InputChannel_inputChannelEmpty) {
            AndroidUtilities.runOnUIThread(() -> callback.run(null, false));
            return;
        }
        TLMethod_channels_getFullChannel req = new TLMethod_channels_getFullChannel();
        req.channel = input;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TLGen_messages_ChatFull) {
                TLGen_messages_ChatFull full = (TLGen_messages_ChatFull) response;
                controller.putUsers(full.users, false);
                controller.putChats(full.chats, false);
                callback.run(full.full_chat != null ? MgVaultCrypto.parseHeader(full.full_chat.about) : null, false);
            } else if (error != null && ("CHANNEL_PRIVATE".equals(error.text) || "CHANNEL_INVALID".equals(error.text))) {
                callback.run(null, false);
            } else {
                callback.run(null, true);
            }
        }));
    }

    /**
     * Looks the vault up: the cached channel first, else the account's dialogs
     * (main list and archive) for a broadcast channel this user created with the
     * vault title. failed runs when the server could not be asked, so a failed
     * lookup never reads as "no vault".
     */
    public static void find(int account, FindCallback done, Runnable failed) {
        long cached = channelId(account);
        Runnable search = () -> searchDialogs(account, 0, 0, 0, null, 0, new ArrayList<>(), done, failed);
        if (cached == 0) {
            search.run();
            return;
        }
        requestHeader(account, cached, (header, error) -> {
            if (error) {
                failed.run();
            } else if (header != null) {
                done.run(cached);
            } else {
                // Deleted, left, or its about field changed: look again.
                remember(account, 0, null);
                search.run();
            }
        });
    }

    private static void searchDialogs(int account, int folderId, int offsetDate, int offsetId, TLGen_InputPeer offsetPeer, int pages, ArrayList<Long> candidates, FindCallback done, Runnable failed) {
        if (pages >= MAX_DIALOG_PAGES) {
            finishFolder(account, folderId, candidates, done, failed);
            return;
        }
        MessagesController controller = MessagesController.getInstance(account);
        TLMethod_messages_getDialogs req = new TLMethod_messages_getDialogs();
        req.folder_id = folderId;
        req.flags |= 2;
        req.offset_date = offsetDate;
        req.offset_id = offsetId;
        req.offset_peer = offsetPeer != null ? offsetPeer : new TLGen_InputPeer_inputPeerEmpty();
        req.limit = DIALOGS_PER_PAGE;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLGen_messages_Dialogs) || response instanceof TLGen_messages_Dialogs_dialogsNotModified) {
                if (error != null) {
                    failed.run();
                } else {
                    finishFolder(account, folderId, candidates, done, failed);
                }
                return;
            }
            TLGen_messages_Dialogs dialogs = (TLGen_messages_Dialogs) response;
            controller.putUsers(dialogs.users, false);
            controller.putChats(dialogs.chats, false);
            for (TLGen_Chat chat : dialogs.chats) {
                if (isCandidate(chat) && !candidates.contains(chat.id)) {
                    candidates.add(chat.id);
                }
            }
            if (response instanceof TLGen_messages_Dialogs_dialogsSlice && !dialogs.dialogs.isEmpty()) {
                // Same offset rule as the dialogs loader: the last dialog with a known top message.
                for (int i = dialogs.dialogs.size() - 1; i >= 0; i--) {
                    TLGen_Dialog dialog = dialogs.dialogs.get(i);
                    long peerId = org.telegram.messenger.DialogObject.getPeerDialogId(dialog.peer);
                    for (TLRPC.Message message : dialogs.messages) {
                        if (message.id == dialog.top_message && MessageObject.getDialogId(message) == peerId) {
                            if (message.date != offsetDate || message.id != offsetId) {
                                searchDialogs(account, folderId, message.date, message.id, controller.getInputPeer(peerId), pages + 1, candidates, done, failed);
                                return;
                            }
                        }
                    }
                }
            }
            finishFolder(account, folderId, candidates, done, failed);
        }));
    }

    private static void finishFolder(int account, int folderId, ArrayList<Long> candidates, FindCallback done, Runnable failed) {
        if (folderId == 0) {
            searchDialogs(account, 1, 0, 0, null, 0, candidates, done, failed);
        } else {
            checkCandidates(account, candidates, done, failed);
        }
    }

    private static void checkCandidates(int account, ArrayList<Long> candidates, FindCallback done, Runnable failed) {
        if (candidates.isEmpty()) {
            done.run(0);
            return;
        }
        long chatId = candidates.remove(0);
        requestHeader(account, chatId, (header, error) -> {
            if (error) {
                failed.run();
            } else if (header != null) {
                if (channelId(account) != chatId) {
                    remember(account, chatId, null);
                }
                done.run(chatId);
            } else {
                checkCandidates(account, candidates, done, failed);
            }
        });
    }

    /** Creates the channel with a fresh header and keeps the key. done(0) on failure. */
    public static void create(int account, String passphrase, FindCallback done) {
        Utilities.globalQueue.postRunnable(() -> {
            MgVaultCrypto.NewVault created = MgVaultCrypto.create(passphrase);
            AndroidUtilities.runOnUIThread(() -> {
                if (created == null) {
                    done.run(0);
                    return;
                }
                TLMethod_channels_createChannel req = new TLMethod_channels_createChannel();
                req.broadcast = true;
                req.title = TITLE;
                req.about = MgVaultCrypto.formatHeader(created.header);
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (!(response instanceof TLGen_Updates)) {
                        done.run(0);
                        return;
                    }
                    MessagesController controller = MessagesController.getInstance(account);
                    TLGen_Updates updates = (TLGen_Updates) response;
                    controller.processUpdates(updates, false);
                    controller.putUsers(updates.users, false);
                    controller.putChats(updates.chats, false);
                    long chatId = 0;
                    for (TLGen_Chat chat : updates.chats) {
                        if (chat instanceof TLGen_Chat_channel) {
                            chatId = chat.id;
                            break;
                        }
                    }
                    if (chatId == 0) {
                        done.run(0);
                        return;
                    }
                    remember(account, chatId, created.key);
                    NotificationsController.getInstance(account).setDialogNotificationsSettings(-chatId, 0, NotificationsController.SETTING_MUTE_FOREVER);
                    done.run(chatId);
                }));
            });
        });
    }

    /** Derives the key off the UI thread and keeps it when the check blob opens. */
    public static void unlock(int account, long chatId, String passphrase, ResultCallback done, Runnable failed) {
        requestHeader(account, chatId, (header, error) -> {
            if (error) {
                failed.run();
                return;
            } else if (header == null) {
                done.run(false);
                return;
            }
            Utilities.globalQueue.postRunnable(() -> {
                byte[] key = MgVaultCrypto.deriveKey(passphrase, header);
                boolean ok = key != null && MgVaultCrypto.checkKey(key, header);
                AndroidUtilities.runOnUIThread(() -> {
                    if (ok) {
                        remember(account, chatId, key);
                        refreshDialogPreview(account);
                    }
                    done.run(ok);
                });
            });
        });
    }
}
