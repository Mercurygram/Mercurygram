package it.belloworld.mercurygram.vault;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.Utilities;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The crypto and the formats of the encrypted vault: a private broadcast
 * channel whose message texts are AES-256-GCM ciphertext under a key derived
 * from a passphrase with scrypt. The Desktop client reads and writes the same
 * bytes; the format is MercurygramVault.md at the root of this repository,
 * which also holds a known-answer vector both clients reproduce.
 *
 * <p>Nothing here knows about accounts or TL objects.
 */
public final class MgVaultCrypto {

    public static final int KEY_SIZE = 32;
    public static final int SALT_SIZE = 16;
    public static final int NONCE_SIZE = 12;
    /** Longest note JSON one message carries: "mgv1:" + base64url stays within 4096. */
    public static final int PART_BUDGET = 3000;

    private static final String MAGIC = "mgvault1";
    private static final byte[] AAD = "mgvault1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHECK = "mgvault-check".getBytes(StandardCharsets.US_ASCII);
    private static final String PREFIX = "mgv1:";
    private static final int TAG_SIZE = 16;
    /** 128 * r * N past this is more than a phone should be asked for. */
    private static final long MAX_MEMORY = 256L * 1024 * 1024;

    private static final SecureRandom random = new SecureRandom();

    private MgVaultCrypto() {
    }

    /** The about field of the vault channel. */
    public static final class Header {
        public byte[] salt;
        public int logN = 17;
        public int r = 8;
        public int p = 1;
        public byte[] check;
    }

    /** A formatting entity, Bot API names. Offsets and lengths are UTF-16 units. */
    public static final class Entity {
        public String type;
        public int offset;
        public int length;
        public String language; // pre
        public String url; // text_link
        public long userId; // text_mention
        public long customEmojiId; // custom_emoji

        public Entity(String type, int offset, int length) {
            this.type = type;
            this.offset = offset;
            this.length = length;
        }

        Entity copy(int offset, int length) {
            Entity result = new Entity(type, offset, length);
            result.language = language;
            result.url = url;
            result.userId = userId;
            result.customEmojiId = customEmojiId;
            return result;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Entity)) {
                return false;
            }
            Entity e = (Entity) o;
            return offset == e.offset && length == e.length && userId == e.userId
                && customEmojiId == e.customEmojiId && Objects.equals(type, e.type)
                && Objects.equals(language, e.language) && Objects.equals(url, e.url);
        }

        @Override
        public int hashCode() {
            return Objects.hash(type, offset, length);
        }
    }

    public static final class Note {
        public String text;
        public List<Entity> entities = new ArrayList<>();

        public Note(String text) {
            this.text = text;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Note && Objects.equals(text, ((Note) o).text)
                && Objects.equals(entities, ((Note) o).entities);
        }

        @Override
        public int hashCode() {
            return Objects.hash(text, entities);
        }
    }

    public static final class NewVault {
        public Header header;
        public byte[] key;
    }

    private static boolean validParameters(int logN, int r, int p) {
        return logN >= 10 && logN <= 20 && r >= 1 && r <= 16 && p >= 1 && p <= 4
            && 128L * r * (1L << logN) <= MAX_MEMORY;
    }

    private static byte[] randomBytes(int size) {
        byte[] result = new byte[size];
        random.nextBytes(result);
        return result;
    }

    /** Null for anything that is not a header with parameters a phone can run. */
    public static Header parseHeader(String about) {
        if (about == null) {
            return null;
        }
        String[] tokens = about.trim().split(" +");
        if (tokens.length == 0 || !MAGIC.equals(tokens[0])) {
            return null;
        }
        Header result = new Header();
        int seen = 0;
        try {
            for (int i = 1; i < tokens.length; i++) {
                int split = tokens[i].indexOf('=');
                if (split <= 0) {
                    continue;
                }
                String key = tokens[i].substring(0, split);
                String value = tokens[i].substring(split + 1);
                switch (key) {
                    case "s":
                        result.salt = Base64.decode(value, Base64.NO_WRAP);
                        seen |= 1;
                        break;
                    case "n":
                        result.logN = Integer.parseInt(value);
                        seen |= 2;
                        break;
                    case "r":
                        result.r = Integer.parseInt(value);
                        seen |= 4;
                        break;
                    case "p":
                        result.p = Integer.parseInt(value);
                        seen |= 8;
                        break;
                    case "c":
                        result.check = Base64.decode(value, Base64.NO_WRAP);
                        seen |= 16;
                        break;
                }
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (seen != 31 || result.salt == null || result.salt.length == 0
            || result.check == null || result.check.length <= NONCE_SIZE + TAG_SIZE
            || !validParameters(result.logN, result.r, result.p)) {
            return null;
        }
        return result;
    }

    public static String formatHeader(Header header) {
        return MAGIC
            + " s=" + Base64.encodeToString(header.salt, Base64.NO_WRAP)
            + " n=" + header.logN
            + " r=" + header.r
            + " p=" + header.p
            + " c=" + Base64.encodeToString(header.check, Base64.NO_WRAP);
    }

    /** scrypt over the NFC UTF-8 passphrase; slow (about 128 MiB), keep it off the UI thread. Null on failure. */
    public static byte[] deriveKey(String passphrase, Header header) {
        if (!validParameters(header.logN, header.r, header.p)) {
            return null;
        }
        byte[] password = Normalizer.normalize(passphrase, Normalizer.Form.NFC).getBytes(StandardCharsets.UTF_8);
        long n = 1L << header.logN;
        // scrypt needs 128 * r * (N + p) bytes and a little more; BoringSSL's
        // 32 MiB default refuses n = 17.
        long maxMem = 128L * header.r * (n + header.p) + 1024 * 1024;
        byte[] result = new byte[KEY_SIZE];
        if (Utilities.scrypt(password, header.salt, n, header.r, header.p, maxMem, result) != 1) {
            return null;
        }
        return result;
    }

    /** nonce || ciphertext || tag, "mgvault1" as additional data. A null nonce picks a random one. */
    public static byte[] seal(byte[] key, byte[] plain, byte[] nonce) {
        if (nonce == null) {
            nonce = randomBytes(NONCE_SIZE);
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_SIZE * 8, nonce));
            cipher.updateAAD(AAD);
            byte[] body = cipher.doFinal(plain);
            byte[] result = new byte[nonce.length + body.length];
            System.arraycopy(nonce, 0, result, 0, nonce.length);
            System.arraycopy(body, 0, result, nonce.length, body.length);
            return result;
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    public static byte[] open(byte[] key, byte[] sealed) {
        if (key == null || key.length != KEY_SIZE || sealed == null || sealed.length < NONCE_SIZE + TAG_SIZE) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_SIZE * 8, sealed, 0, NONCE_SIZE));
            cipher.updateAAD(AAD);
            return cipher.doFinal(sealed, NONCE_SIZE, sealed.length - NONCE_SIZE);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    public static byte[] sealCheck(byte[] key, byte[] nonce) {
        return seal(key, CHECK, nonce);
    }

    public static boolean checkKey(byte[] key, Header header) {
        return Arrays.equals(open(key, header.check), CHECK);
    }

    /** A fresh header for a new vault, and the key the passphrase derives to. */
    public static NewVault create(String passphrase) {
        NewVault result = new NewVault();
        result.header = new Header();
        result.header.salt = randomBytes(SALT_SIZE);
        result.key = deriveKey(passphrase, result.header);
        if (result.key == null) {
            return null;
        }
        result.header.check = sealCheck(result.key, null);
        return result.header.check != null ? result : null;
    }

    private static final List<String> PLAIN_TYPES = Arrays.asList(
        "bold", "italic", "underline", "strikethrough", "spoiler", "code",
        "blockquote", "expandable_blockquote");

    public static byte[] serializeNote(Note note) {
        try {
            JSONObject object = new JSONObject();
            object.put("t", note.text);
            if (!note.entities.isEmpty()) {
                JSONArray entities = new JSONArray();
                for (Entity entity : note.entities) {
                    JSONObject e = new JSONObject();
                    e.put("type", entity.type);
                    e.put("offset", entity.offset);
                    e.put("length", entity.length);
                    switch (entity.type) {
                        case "pre":
                            if (entity.language != null && !entity.language.isEmpty()) {
                                e.put("language", entity.language);
                            }
                            break;
                        case "text_link":
                            e.put("url", entity.url);
                            break;
                        case "text_mention":
                            // Ids are decimal strings, so no reader rounds one through a double.
                            e.put("user_id", Long.toString(entity.userId));
                            break;
                        case "custom_emoji":
                            e.put("custom_emoji_id", Long.toString(entity.customEmojiId));
                            break;
                    }
                    entities.put(e);
                }
                object.put("e", entities);
            }
            return object.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            return null;
        }
    }

    private static long parseId(JSONObject object, String key) {
        try {
            return Long.parseLong(object.optString(key, ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Entities of an unknown type, or that do not fit the text, are dropped. */
    public static Note parseNote(byte[] json) {
        try {
            JSONObject object = new JSONObject(new String(json, StandardCharsets.UTF_8));
            Object text = object.opt("t");
            if (!(text instanceof String)) {
                return null;
            }
            Note result = new Note((String) text);
            JSONArray entities = object.optJSONArray("e");
            int length = result.text.length();
            for (int i = 0; entities != null && i < entities.length(); i++) {
                JSONObject e = entities.optJSONObject(i);
                if (e == null) {
                    continue;
                }
                Entity entity = new Entity(e.optString("type", ""), e.optInt("offset", -1), e.optInt("length", 0));
                if (entity.offset < 0 || entity.length <= 0 || entity.offset > length - entity.length) {
                    continue;
                }
                if (PLAIN_TYPES.contains(entity.type)) {
                    result.entities.add(entity);
                } else if ("pre".equals(entity.type)) {
                    entity.language = e.optString("language", "");
                    result.entities.add(entity);
                } else if ("text_link".equals(entity.type)) {
                    entity.url = e.optString("url", "");
                    if (!entity.url.isEmpty()) {
                        result.entities.add(entity);
                    }
                } else if ("text_mention".equals(entity.type)) {
                    entity.userId = parseId(e, "user_id");
                    if (entity.userId > 0) {
                        result.entities.add(entity);
                    }
                } else if ("custom_emoji".equals(entity.type)) {
                    entity.customEmojiId = parseId(e, "custom_emoji_id");
                    if (entity.customEmojiId != 0) {
                        result.entities.add(entity);
                    }
                }
            }
            return result;
        } catch (JSONException e) {
            return null;
        }
    }

    public static boolean isVaultMessage(CharSequence text) {
        return text != null && text.length() >= PREFIX.length() && PREFIX.contentEquals(text.subSequence(0, PREFIX.length()));
    }

    /** The message text for one note, which must fit PART_BUDGET. Null on failure. */
    public static String encryptNote(byte[] key, Note note, byte[] nonce) {
        byte[] json = serializeNote(note);
        byte[] sealed = json != null ? seal(key, json, nonce) : null;
        if (sealed == null) {
            return null;
        }
        return PREFIX + Base64.encodeToString(sealed, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    public static Note decryptNote(byte[] key, String text) {
        if (!isVaultMessage(text)) {
            return null;
        }
        byte[] sealed;
        try {
            String body = text.substring(PREFIX.length()).trim();
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_')) {
                    return null;
                }
            }
            sealed = Base64.decode(body, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        } catch (IllegalArgumentException e) {
            return null;
        }
        byte[] opened = open(key, sealed);
        return opened != null ? parseNote(opened) : null;
    }

    private static Note slice(Note note, int from, int till) {
        Note result = new Note(note.text.substring(from, till));
        for (Entity entity : note.entities) {
            int start = Math.max(entity.offset, from);
            int end = Math.min(entity.offset + entity.length, till);
            if (start >= end) {
                continue;
            }
            boolean cut = start != entity.offset || end != entity.offset + entity.length;
            if (cut && "custom_emoji".equals(entity.type)) {
                continue;
            }
            result.entities.add(entity.copy(start - from, end - start));
        }
        return result;
    }

    private static boolean fits(Note note, int from, int till, int budget) {
        byte[] json = serializeNote(slice(note, from, till));
        return json != null && json.length <= budget;
    }

    /**
     * Cuts a note into parts whose JSON stays within budget bytes, preferably after
     * a newline or a space and never inside a surrogate pair. Entities are clipped
     * to their part; a custom emoji the cut goes through is dropped.
     */
    public static List<Note> split(Note note, int budget) {
        List<Note> result = new ArrayList<>();
        int size = note.text.length();
        int from = 0;
        while (true) {
            if (fits(note, from, size, budget)) {
                result.add(slice(note, from, size));
                break;
            }
            // The JSON only grows with the slice, so the longest part that fits
            // is found by bisection over its end.
            int good = from + 1;
            int bad = size;
            while (bad - good > 1) {
                int middle = good + (bad - good) / 2;
                if (fits(note, from, middle, budget)) {
                    good = middle;
                } else {
                    bad = middle;
                }
            }
            int till = good;
            int floor = from + (till - from) / 2;
            for (char separator : new char[] {'\n', ' '}) {
                int found = note.text.lastIndexOf(separator, till - 1);
                if (found >= floor) {
                    till = found + 1;
                    break;
                }
            }
            if (till - from > 1 && Character.isHighSurrogate(note.text.charAt(till - 1))) {
                till--;
            }
            result.add(slice(note, from, till));
            from = till;
        }
        return result;
    }
}
