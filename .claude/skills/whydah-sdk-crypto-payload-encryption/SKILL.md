---
name: whydah-sdk-crypto-payload-encryption
description: Explains how Whydah-Java-SDK's CryptoUtil/ExchangeableKey encrypt and decrypt STS/UAS response payloads with AES-CBC and PBKDF2-derived keys, and the old-key/new-key fallback that lets keys rotate without downtime. Use when a response fails to decrypt, you see "Unable to update CryptoUtil with new cryptokey" in logs, you're touching CryptoUtil/ExchangeableKey/CommandGetApplicationKey, or you need to understand why decrypt() silently returns ciphertext instead of throwing.
---

# CryptoUtil / ExchangeableKey payload encryption

Files: `src/main/java/net/whydah/sso/session/baseclasses/CryptoUtil.java` and
`ExchangeableKey.java` in the same package. Used from
`BaseHttpGetHystrixCommand` / `BaseHttpPostHystrixCommand` / `BaseHttpPutHystrixCommand` /
`BaseHttpDeleteHystrixCommand` (decrypt only) and from `DefaultWhydahApplicationSession`
and the legacy `WhydahApplicationSessionOld` (key rotation).

## It's a static, process-wide, opt-in singleton

`CryptoUtil` holds two `static` fields: `myKey` and `myOldKey` (both `ExchangeableKey`).
There is no per-session or per-`WhydahApplicationSession`-instance key — if a JVM hosts
multiple application sessions with different app credentials, they share one `CryptoUtil`
key slot and will stomp on each other's keys.

Encryption is disabled until a key is set: `isEncryptionEnabled()` just checks
`myKey.getEncryptionKey() != null`. A fresh `CryptoUtil` (nothing called yet) makes
`encrypt()`/`decrypt()` no-ops that pass the string through unchanged.

## Where the real key comes from (not local PBKDF2 derivation)

There are two ways to arm `CryptoUtil`, and they're not interchangeable:

- `CryptoUtil.setEncryptionSecretAndIv(secret, iv)` derives a key from a passphrase with
  `PBKDF2WithHmacSHA1`, **65536 iterations, a freshly-generated random 16-byte salt that is
  never stored or transmitted**. Two independent callers deriving from the "same" secret
  will NOT get the same key, because the salt differs each call. This path is only useful
  for local/test encryption of a value you'll decrypt yourself in the same process
  (see `EncryptedPayloadAndKeyhandlingTests.testCreateAndShipKeys`).
- `CryptoUtil.setExchangeableKey(ExchangeableKey)` installs an already-derived key+IV
  verbatim. This is the real production path: `DefaultWhydahApplicationSession` (around
  `setApplicationSessionParameters`, line ~555, and the renew path around line ~498) calls
  `new CommandGetApplicationKey(sts, applicationTokenId).execute()` to fetch the key the
  *server* derived, wraps the resulting string in `new ExchangeableKey(jsonString)`, and
  feeds that into `CryptoUtil.setExchangeableKey(...)`. The client never derives the
  production key itself — it only unwraps what STS hands back.

Don't assume you can swap in `setEncryptionSecretAndIv` where production code uses
`setExchangeableKey`; they produce unrelated keys.

## Key rotation: old/new fallback

`setExchangeableKey()` (CryptoUtil.java:27-41) is the whole rotation mechanism:

```java
if (existingKey != null && myKey.toJsonEncoded().equalsIgnoreCase(existingKey.toJsonEncoded())) {
    // same key — don't touch myOldKey
} else {
    myOldKey.setEncryptionKey(myKey.getEncryptionKey());
    myOldKey.setIv(myKey.getIv());
}
myKey = new ExchangeableKey(exchangeableKey.toJsonEncoded());
```

i.e. the *current* key becomes `myOldKey` only when the incoming key actually differs, then
`myKey` becomes the new one. `decrypt()` then tries `myKey` first and, on any exception,
retries with `myOldKey` (only if `myOldKey.getIv() != null`) before giving up. This is what
lets a key rotation on the server roll forward without dropping in-flight responses that
were encrypted with the previous key — but it only buffers **one** generation back. A
second rotation before all old-key-encrypted responses have drained will lose that
grace window, since `myOldKey` only ever mirrors the single most-recent prior key.

## `decrypt()` never throws — failures are silent

`decrypt()` (CryptoUtil.java:74-97) catches every exception internally (both the
primary-key attempt and the old-key fallback attempt) and logs at `warn`. If *both* fail,
it falls through to the final `return enc;` — the caller gets back the **raw ciphertext
string**, not plaintext, not an exception. Callers like `BaseHttpGetHystrixCommand`
(line ~117) wrap the call in `try { responseAsText = CryptoUtil.decrypt(responseAsText); }
catch (Exception e) { log.info("Unable to decrypt - wrong cryptokey?", ...); }` — that
catch block is effectively dead code, since `decrypt()` doesn't propagate. If downstream
XML/JSON parsing of a response blows up with garbage input, check whether `decrypt()`
silently gave up (grep logs for `"trying fallback to old key"` / the second warn) before
assuming the parser is broken.

## The "base64" gate is actually a hex gate (and it's an accident that it works)

`checkForBase64EncodesdString()` (CryptoUtil.java:103, note the typo in the name) is used
to decide whether `decrypt()` should even attempt decryption. But `encrypt()` produces
**hex**, not base64: `Hex.encodeHexString(cipher.doFinal(...))`. The regex
`^([A-Za-z0-9+/]{4})*([A-Za-z0-9+/]{4}|[A-Za-z0-9+/]{3}=|[A-Za-z0-9+/]{2}==)$` happens to
also match a pure lowercase-hex string, but only because:
1. hex characters (`0-9a-f`) are a subset of the base64 alphabet, and
2. AES/CBC ciphertext is always a whole number of 16-byte blocks, so its hex encoding
   (2 hex chars/byte) is always a multiple of 32 characters — always divisible by 4,
   satisfying the regex's grouping without needing `=` padding.

If this cipher or padding scheme ever changes to something that isn't block-aligned to a
multiple of 16 bytes, this check will start silently rejecting valid ciphertext (treating
it as "not encoded", returning it unchanged instead of decrypting).

## `setEncryptionSecretAndIv` AES-256 comment vs. actual key size

`CryptoUtil.setEncryptionSecretAndIv()` (line 51) builds its `PBEKeySpec` with a **128**-bit
key length despite the inline comment `// AES-256`:
```java
KeySpec spec = new PBEKeySpec(secret.toCharArray(), salt, 65536, 128); // AES-256
```
`ExchangeableKey.setEncryptionSecret()` (ExchangeableKey.java:83), the other place that
derives a key from a secret, correctly requests `256`. If you're debugging a key-size
mismatch (e.g. `InvalidKeyException` on `Cipher.init`), check which of these two methods
produced the key — they're not equivalent despite the near-identical code.

## Debugging tip: NPE buried in "Unable to update CryptoUtil with new cryptokey"

`ExchangeableKey(String jsonEncodedKey)` (ExchangeableKey.java:29-41) swallows all parse
errors itself (`catch (Exception e) { log.warn(...); }`), leaving `encryptionKey`/`iv` as
`null` with no exception surfaced at that point. The NPE actually happens one step later:
`CryptoUtil.setExchangeableKey()` calls `exchangeableKey.toJsonEncoded()`, which calls
`iv.getIV()` / `encoder.encodeToString(encryptionKey)` on those still-`null` fields. *That*
NPE is what gets caught and logged as `"Unable to update CryptoUtil with new cryptokey"` in
`DefaultWhydahApplicationSession`/`WhydahApplicationSessionOld`. So: if you see that warning
with a `NullPointerException` cause, the root cause is almost always a malformed or empty
response body from the STS `get_application_key` endpoint (`CommandGetApplicationKey`),
not a bug in the crypto code itself — check what STS actually returned for that
`applicationTokenId` before digging into `CryptoUtil`.

## What this skill does NOT cover

No code in `src/main` ever calls `CryptoUtil.encrypt()` — only the SDK's own test file
(`EncryptedPayloadAndKeyhandlingTests`) exercises `encrypt()`. In production, encryption is
one-directional from the SDK's point of view: STS/UAS encrypt responses, the SDK only
decrypts them (`Base*HystrixCommand.decrypt(responseAsText)`). Outbound request payloads
are not encrypted by this layer. XML token (de)serialization (`ApplicationTokenMapper`
etc.) and the Hystrix command/retry machinery are covered by `whydah-sdk-development`
and `whydah-sts-development` — not duplicated here.
