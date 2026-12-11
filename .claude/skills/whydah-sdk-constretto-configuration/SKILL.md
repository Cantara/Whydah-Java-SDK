---
name: whydah-sdk-constretto-configuration
description: Covers the org.constretto-based configuration pattern for wiring Whydah-Java-SDK clients (STS/UAS/CRM/report-service URLs and app credentials) via property files instead of hardcoded constructor args — including the two sibling constructors' inconsistent null/strict handling and the package-private WhydahInternalConstrettoUtils helper. Use when adding or debugging a `ConstrettoConfiguration` constructor on a Whydah base client, when a consumer app's `.properties`/Constretto setup is missing a key and the client either silently gets a null URL or throws, or when deciding whether to reuse WhydahInternalConstrettoUtils from outside its package (you can't — it's package-private).
---

# Whydah SDK: Constretto Configuration Wiring

How `net.whydah.sso.session.baseclasses` wires STS/UAS (and friends) from
`org.constretto.ConstrettoConfiguration` instead of hardcoded strings, and why the two
client base classes behave differently when a key is missing.

## The dependency

`pom.xml` pulls in `org.constretto:constretto-core:2.2.3` (with `javax.annotation:jsr250-api`
and `junit` excluded). Nothing in `src/test` actually exercises the
`ConstrettoConfiguration` constructors below — they're untested. Verify behavior with a
real integration test before relying on edge cases here.

## The helper: `WhydahInternalConstrettoUtils`

`src/main/java/net/whydah/sso/session/baseclasses/WhydahInternalConstrettoUtils.java` is
**package-private** (no `public` on the class) with two **static package-private** methods:

```java
static String getStringOrDefault(ConstrettoConfiguration configuration, String key, String defaultValue)
static String getStringOrThrow(ConstrettoConfiguration configuration, String key)
```

- `getStringOrDefault`: checks `configuration.hasValue(key)` first; if present but
  evaluation throws `ConstrettoExpressionException` or `ConstrettoConversionException`,
  it logs a warning and falls back to `defaultValue` rather than propagating.
- `getStringOrThrow`: throws `IllegalArgumentException` if the key has no value — does
  **not** catch the two Constretto exceptions, so a present-but-unparseable value still
  throws that.

Because the class and both methods are package-private, you cannot call
`WhydahInternalConstrettoUtils` from outside `net.whydah.sso.session.baseclasses` — not
from a consuming application, not even from another SDK package. It exists purely to
de-duplicate the two constructors below. If you need the same tolerant-default behavior
in your own code, copy the pattern, don't try to import the class.

## Two sibling constructors, two different failure modes

Both `BaseWhydahServiceClient` and `BaseDevelopmentWhydahServiceClient` have a
`ConstrettoConfiguration` constructor, but they don't share logic consistently — this is
the actual gotcha to know before touching either one.

### `BaseWhydahServiceClient(ConstrettoConfiguration configuration)`

Does **not** use `WhydahInternalConstrettoUtils` at all:

- URLs (`securitytokenservice`, `useradminservice`, `crmservice`, `reportservice`) are
  each manually gated with `configuration.hasValue(key)`; missing → field stays `null`.
- `applicationid`, `applicationname`, `applicationsecret` are read with a bare
  `configuration.evaluateToString(key)` — **no `hasValue` check, no try/catch**. If any
  of those three keys is absent, this throws whatever Constretto throws
  (`ConstrettoExpressionException`), uncaught, straight out of the constructor.

So: optional-looking URL fields degrade to `null` silently, but the three credential
fields are effectively mandatory and fail loudly and immediately.

### `BaseDevelopmentWhydahServiceClient(ConstrettoConfiguration configuration)`

Uses `WhydahInternalConstrettoUtils.getStringOrDefault(configuration, key, null)` for
**everything**, including `applicationid`/`applicationname`/`applicationsecret` and the
extra `useridentitybackend` URL that `BaseWhydahServiceClient` doesn't have. Nothing
throws here. Instead:

```java
if (applicationid == null || applicationname == null || applicationsecret == null) {
    this.applicationCredential = null;     // and getWAS() is never called
} else {
    this.applicationCredential = new ApplicationCredential(applicationid, applicationname, applicationsecret);
    getWAS();
}
```

If credentials are incomplete, the constructor **returns successfully** with
`applicationCredential == null` and skips the eager `getWAS()` call entirely — no
exception. The failure is deferred: the first real call (`getMyAppTokenID()`,
`getUserToken(...)`, etc.) will lazily call `getWAS()`, which calls
`WhydahApplicationSession.getInstance(..., applicationCredential)` with a `null`
credential. `wasRef` is a **static** field, so if any other instance in the same JVM
already initialized the singleton with real credentials, this half-configured instance
will silently "inherit" that session instead of ever surfacing the missing config.

### Practical implication

If you're wiring a new client via Constretto and a property key is misspelled or missing
from the `.properties` file:
- Through `BaseWhydahServiceClient`: you get an immediate, loud exception at startup —
  easy to diagnose.
- Through `BaseDevelopmentWhydahServiceClient`: you get a silently-constructed client
  that either NPEs later deep in `WhydahApplicationSession.getInstance` or quietly shares
  another instance's singleton session, depending on JVM/call order. Harder to diagnose —
  check `applicationCredential` isn't null before trusting a dev-client built this way.

## Expected Constretto keys

Both constructors read the same flat string keys (no prefix/namespace observed in this
repo): `securitytokenservice`, `useradminservice`, `crmservice`, `reportservice`,
`applicationid`, `applicationname`, `applicationsecret`. `BaseDevelopmentWhydahServiceClient`
additionally reads one more key the other class doesn't have: `useridentitybackend`
(mapped to its extra `uri_useridentitybackend_service` field). There's no shared
constant class for these key names in `baseclasses` — they're inline string literals,
independently duplicated in both constructors, so a typo in one is not caught by the
compiler and has no effect on the other class's literals.

## Related SDK constructors (not Constretto, same classes)

Both classes also have a `Properties`-based constructor doing the same URI/credential
wiring via `properties.getProperty(key)` with the identical key names — useful if you
want the same configurability without the Constretto dependency. It has the same
`null`-tolerant style as `BaseDevelopmentWhydahServiceClient`'s Constretto constructor
(no eager validation of required fields before calling `getWAS()`), so the same
"deferred, silent failure" caveat applies there too.
