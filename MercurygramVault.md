# Mercurygram encrypted vault

A personal notes chat that Telegram cannot read, in the spirit of Signal's
"Note to Self". The notes live in a private broadcast channel the client
creates on the user's account, so every logged-in device sees them, but each
message text is ciphertext: the key comes from a passphrase the user types once
per device, and it never leaves the device.

This file is the wire format, shared by the Android and Desktop clients. A note
written on one must be readable on the other, so both follow it byte for byte
where it says so, and both reproduce the known-answer vector at the end.

## What Telegram still sees

The vault hides the contents of the notes, nothing else. Telegram (and anyone
with access to the account) can still see:

- that a channel exists, its title, its creation date and its about field
  (which holds the KDF salt and the check blob below, not the passphrase);
- how many messages it holds, when each was sent, edited or deleted;
- the size of each ciphertext, so roughly how long each note is.

The passphrase is the only way back to the notes. **A lost passphrase means
the notes are gone for good**: there is no recovery, no reset, and Telegram
cannot help.

Version 1 is text only, with formatting. Media, stickers, GIFs, voice and video
messages, polls, contacts, locations, dice, inline results and forwards are
refused in the vault by both clients: they would land on the server in the
clear. Cloud drafts are not uploaded for the vault either, for the same reason.
Server-side search cannot see into the notes and is not supported.

## The channel

| Field | Value |
|---|---|
| type | broadcast channel (`channels.createChannel` with `broadcast`), private, created by the user |
| title | `Mercurygram Vault` (the user may rename it; see Discovery) |
| about | the header, one line, at most 255 characters |
| notifications | muted by the creating client |

### The header

```
mgvault1 s=<salt> n=<logN> r=<r> p=<p> c=<check>
```

Fields are separated by one space and appear in this order; a reader splits on
spaces, requires the first token to be `mgvault1`, and reads the `key=value`
tokens in any order, ignoring keys it does not know.

| Key | Meaning |
|---|---|
| `s` | The scrypt salt, 16 random bytes, standard base64 with padding (24 characters). |
| `n` | log2 of the scrypt cost N. Writers use 17 (N = 131072). |
| `r` | scrypt block size. Writers use 8. |
| `p` | scrypt parallelism. Writers use 1. |
| `c` | The check blob, standard base64 with padding. |

A reader refuses a header whose parameters fall outside `10 <= n <= 20`,
`1 <= r <= 16`, `1 <= p <= 4` or `128 * r * 2^n > 256 MiB`: a phone has to run
the KDF.

### Discovery

Each client caches the vault channel id per account. When it has none, it walks
the account's dialogs (`messages.getDialogs`, main list and archive) for a
broadcast channel the user created whose title is `Mercurygram Vault`, and
confirms it with `channels.getFullChannel`: the about field must parse as a
header. A vault the user renamed is still found through the cached id on the
devices that already know it; a new device needs the original title.

## Key derivation

```
K = scrypt(P = UTF-8(NFC(passphrase)), S = salt, N = 2^n, r, p, dkLen = 32)
```

The passphrase is Unicode NFC-normalized and UTF-8 encoded, nothing trimmed.
scrypt is the one memory-hard KDF both clients have (OpenSSL on Desktop,
BoringSSL on Android, both `EVP_PBE_scrypt`). With n = 17 and r = 8 it needs
128 MiB; OpenSSL's default `maxmem` is 32 MiB, so callers pass a larger one.

## AES-256-GCM

Every sealed value is `nonce(12) || ciphertext || tag(16)` under key K, with
the 8 bytes `mgvault1` as additional authenticated data. The nonce is 12 random
bytes, fresh for each seal (also for an edit). A value that fails to open is
treated as not ours.

### The check blob

`c` is the seal of the 13 ASCII bytes `mgvault-check`. A passphrase is right
when `c` opens under the K it derives to and yields those bytes.

## A note

Message text:

```
mgv1:<base64url, no padding, of seal(note JSON)>
```

The message carries no entities on the wire; the formatting is inside the
ciphertext. The note JSON is UTF-8:

```json
{"t":"Hello, vault!","e":[{"type":"bold","offset":0,"length":5}]}
```

| Key | Meaning |
|---|---|
| `t` | The note text. |
| `e` | Optional, empty when missing. The formatting entities. |

An entity is `{"type", "offset", "length"}` plus the field its type needs.
`offset` and `length` are UTF-16 code units, as in MTProto and in a Java
String. Ids are **decimal strings**, not numbers (a JSON number is a double in
some readers and would round an id past 2^53). The names follow the Bot API:

| `type` | Extra field |
|---|---|
| `bold`, `italic`, `underline`, `strikethrough`, `spoiler`, `code` | none |
| `pre` | `language`, optional |
| `text_link` | `url` |
| `text_mention` | `user_id` (decimal string) |
| `custom_emoji` | `custom_emoji_id` (decimal string) |
| `blockquote`, `expandable_blockquote` | none |

Entities a client detects on its own (`url`, `email`, `mention`, `hashtag`,
`cashtag`, `bot_command`, `phone_number`) are not stored; readers detect them
again. A reader drops an entity of a type it does not know, or one that does not
fit the text, and keeps the rest of the note. Key order and JSON whitespace are
free: readers parse, they never compare JSON bytes.

### Long notes

Telegram caps a message at 4096 characters. A note whose message text would be
longer is sent as several messages, each a complete note of its own: the text
is cut so that each part's note JSON stays within 3000 UTF-8 bytes (which keeps
`mgv1:` plus the base64url within 4096), preferably after a newline or a space,
never inside a surrogate pair, and every entity is clipped to the part it falls
in. Readers do nothing special: each part is shown as its own message. An edit
must fit in one message; a longer edit is refused.

## Unlocking on a device

Once a passphrase checks out, the client keeps K on the device so the user does
not type it again, protected by what the platform offers: on Desktop the local
storage key (the local passcode, when one is set); on Android a key in the
Android Keystore. "Lock on this device" forgets K. Without K the client shows a
placeholder for each note and refuses to send: it never sends plaintext to the
vault.

## Known-answer vector

Both clients reproduce these bytes exactly.

| Input | Value |
|---|---|
| passphrase | `correct horse battery staple` |
| salt | bytes `00 01 02 ... 0f` |
| n, r, p | 17, 8, 1 |
| check nonce | bytes `a0 a1 ... ab` |
| note nonce | bytes `b0 b1 ... bb` |
| note JSON | `{"t":"Hello, vault!","e":[{"type":"bold","offset":0,"length":5}]}` |

| Output | Value |
|---|---|
| K (hex) | `1b2946da71f41179e83b99dc33842d15741b87c4121c8c7f3781c1df864fb58b` |
| about | `mgvault1 s=AAECAwQFBgcICQoLDA0ODw== n=17 r=8 p=1 c=oKGio6SlpqeoqaqrJArWCay9q2eIJiPXPCsRFok4Cnf00fNiQ8HGDT0=` |
| message text | `mgv1:sLGys7S1tre4ubq7mOoDab7OVMs8l8t55nPDKwEhqveDQ9gQNQr_8sRjB57o_4hg-Yqg8z39GluZmTN9XVNhlK7RrCW7C3158rydw4O7n3HAuEbzvB0wrurgCR9C` |

Reproduce with Python:

```python
import base64, hashlib
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

K = hashlib.scrypt(b"correct horse battery staple", salt=bytes(range(16)),
                   n=2**17, r=8, p=1, maxmem=256 * 1024 * 1024, dklen=32)
seal = lambda nonce, data: nonce + AESGCM(K).encrypt(nonce, data, b"mgvault1")
check = seal(bytes(range(0xa0, 0xac)), b"mgvault-check")
note = seal(bytes(range(0xb0, 0xbc)),
            b'{"t":"Hello, vault!","e":[{"type":"bold","offset":0,"length":5}]}')
print("mgvault1 s=%s n=17 r=8 p=1 c=%s" % (
    base64.b64encode(bytes(range(16))).decode(), base64.b64encode(check).decode()))
print("mgv1:" + base64.urlsafe_b64encode(note).decode().rstrip("="))
```
