---
name: whydah-sdk-parallel-api-versions
description: Explains why Whydah-Java-SDK ships several parallel classes for the same job — WhydahApplicationSession vs WhydahApplicationSession2 vs the experimental WhydahApplicationSession3 vs the dead WhydahApplicationSessionOld, WhydahUserSession vs WhydahUserSession2, WhydahUtil vs WhydahUtil2 — and which concrete one to pick. Use this when browsing or autocompleting in net.whydah.sso.session or net.whydah.sso.util and more than one similarly-named class/interface shows up, or before wiring a new integration that needs WAS/UserSession/Util.
---

# Whydah SDK: picking the right class among parallel versions

This SDK keeps multiple live implementations of the same abstraction side by side.
They are not drop-in interchangeable despite near-identical names — each belongs to
one of two "tracks" plus one experimental add-on and one dead branch. Read this
before importing any of `WhydahApplicationSession*`, `WhydahUserSession*`, or
`WhydahUtil*`.

## The two tracks, and why they exist

Commit `c6c72784` added `WhydahUtil2` and the "next generation session-helper"
explicitly "to enable side-by-side migration to updated automatic session
management." That's the whole reason these pairs exist: the SDK had to keep the
old call shape compiling for existing consumers while a second, improved shape
matured next to it.

| Track | Application session | User session | Util | Package |
|---|---|---|---|---|
| 1 (legacy-compatible) | `WhydahApplicationSession` (interface) | `WhydahUserSession` | `WhydahUtil` | `net.whydah.sso.session`, `net.whydah.sso.util` |
| 2 (current, recommended) | `WhydahApplicationSession2` (interface) | `WhydahUserSession2` | `WhydahUtil2` | same packages |
| 3 (experimental) | `WhydahApplicationSession3` (interface, in `net.whydah.sso.session.experimental`) | — none — | — none — | `net.whydah.sso.session.experimental` |
| dead | `WhydahApplicationSessionOld` | — | — | `net.whydah.sso.session` |

**One runtime object backs tracks 1, 2 and 3.** `DefaultWhydahApplicationSession`
(`src/main/java/net/whydah/sso/session/DefaultWhydahApplicationSession.java:47`)
declares:
```java
public class DefaultWhydahApplicationSession implements WhydahApplicationSession, WhydahApplicationSession2, WhydahApplicationSession3 {
```
and the package-private `DefaultWhydahApplicationSessionSingleton` holds exactly one
JVM-wide instance of it. So there is only one application-session object ever
created — the three interfaces are different *views* onto it, not three different
sessions. Mixing which view you grab matters because of static typing, not because
of separate state.

## The trap: the view you grab is a compile-time choice, not just a cast

`WhydahApplicationSession.getInstance(sts, appCred)` returns the static type
`WhydahApplicationSession`. `WhydahApplicationSession2.getInstance(sts, appCred)`
(same singleton, re-declared on the subinterface) returns `WhydahApplicationSession2`.
There is **no entry-point `getInstance` on `WhydahApplicationSession3`** at all —
`experimental/WhydahApplicationSession3.java` has zero static factory methods, so
the only way to reach the v3 view is to get a v1/v2 reference and cast it to
`WhydahApplicationSession3` (safe at runtime, since the underlying object always
implements all three — but easy to forget exists).

This bites you downstream because `WhydahUserSession2`'s constructor requires a
`WhydahApplicationSession2`, not a `WhydahApplicationSession`:
```java
public WhydahUserSession2(WhydahApplicationSession2 was, UserCredential userCredential)
```
If you obtained your session with `WhydahApplicationSession.getInstance(...)` (track
1) you cannot pass it to `new WhydahUserSession2(...)` — it won't compile, even
though at runtime it's the exact same `DefaultWhydahApplicationSession` object. You
must call `WhydahApplicationSession2.getInstance(...)` up front if you intend to use
`WhydahUserSession2`/`WhydahUtil2` anywhere downstream. **Pick the track at the
`getInstance(...)` call and stay on it** — don't start with `WhydahApplicationSession`
and reach for `WhydahUserSession2`/`WhydahUtil2` later.

`WhydahUtil` and `WhydahUtil2` are otherwise line-for-line identical (every method —
`logOnUser`, `extendUserSession`, `getPrintableStatus`, `hasValidAdminSession`,
`hasValidWhydahSession`, etc. — just differs in whether the parameter type is
`WhydahApplicationSession` or `WhydahApplicationSession2`), confirmed by diffing
`src/main/java/net/whydah/sso/util/WhydahUtil.java` against `WhydahUtil2.java`.
There is no behavioral upgrade in `WhydahUtil2` — it exists purely so the track-2
call chain type-checks end to end.

## WhydahUserSession vs WhydahUserSession2: this one *does* fix a real bug

Unlike the Util pair, `WhydahUserSession2`'s constructor is not just a retype — it
fixes a genuine defect in `WhydahUserSession`'s constructor
(`src/main/java/net/whydah/sso/session/WhydahUserSession.java:35-39`):
```java
public WhydahUserSession(WhydahApplicationSession was, UserCredential userCredential) {
    if (was == null || !ApplicationTokenID.isValid(was.getActiveApplicationTokenId())) {
        log.error("Error, unable to initialize new user session, application session invalid: " + was.getActiveApplicationTokenId());
        return;
    }
    ...
```
If `was == null`, the guard correctly short-circuits the condition check, but the
**error-logging line still dereferences `was.getActiveApplicationTokenId()`**,
throwing an `NPE` from inside the `log.error(...)` call itself — so the failure you
see is a raw NPE, not the intended diagnostic message. And even when `was` is
non-null but has no valid token, the constructor just logs and `return`s, leaving a
half-built `WhydahUserSession` (its `AtomicReference` fields never populated) that
the caller has no signal was broken.

`WhydahUserSession2` (`WhydahUserSession2.java:38-41`) fixes both:
```java
public WhydahUserSession2(WhydahApplicationSession2 was, UserCredential userCredential) {
    if (was == null || !ApplicationTokenID.isValid(was.getActiveApplicationTokenId())) {
        throw new IllegalArgumentException("Error, unable to initialize new user session, application session invalid: " + (was == null ? "(was == null)" : was.getActiveApplicationTokenId()));
    }
```
It null-checks before formatting the message, and fails fast with an
`IllegalArgumentException` instead of silently handing back a broken object. If you
are instantiating a user session directly (rather than going through
`DefaultWhydahApplicationSession`), prefer `WhydahUserSession2` for this reason alone
— not just to match the "new" track.

## WhydahApplicationSession3: additive, not a replacement, and has no factory

`WhydahApplicationSession3` (`session/experimental/WhydahApplicationSession3.java`)
was introduced in commit `c169ba67` ("Refactoring: WAS/WAS2 api and new experimental
WAS3 api"). Its javadoc is explicit that it's unstable:
> "Experimental interface subject to change at any time... Even the class name and
> location could and probably will change."

What it actually adds over v1/v2:
- `ThreatSignalBuilder threatSignalBuilder()` is a first-class interface method,
  and `reportThreatSignal(Consumer<ThreatSignalBuilder>)` is a default method built
  on it — a lambda-friendly way to build and send a threat signal in one call.
- It drops `checkActiveSession()` (v1/v2 expose both `checkActiveSession()` and
  `hasActiveSession()` — two near-duplicate methods; v3 keeps only
  `hasActiveSession()`). `checkApplicationToken(String)` and the
  `isDisableUpdateAppLink`/`setDisableUpdateAppLink`/`isWhiteListed` surface are
  all still present.

Why v1/v2 can't just add the lambda overload directly: `WhydahApplicationSession`'s
existing `reportThreatSignal(...)` default methods
(`session/WhydahApplicationSession.java:121-159`) all do this internally:
```java
default void reportThreatSignal(String threatMessage) {
    reportThreatSignal(((DefaultWhydahApplicationSession) this).threatSignalBuilder()
            .withText(threatMessage)
            .build());
}
```
They hard-cast `this` to the concrete `DefaultWhydahApplicationSession` class
because `threatSignalBuilder()` isn't part of the `WhydahApplicationSession`/`2`
interface contract. In practice this is harmless only because the single singleton
is always a `DefaultWhydahApplicationSession` — but it means **you cannot safely
implement `WhydahApplicationSession` or `WhydahApplicationSession2` yourself** (e.g.
a test double or alternate implementation): calling any `reportThreatSignal(...)`
convenience overload on your own implementation throws `ClassCastException`. `WAS3`
fixes this properly by putting `threatSignalBuilder()` on the interface itself.

To get the v3 view in practice, cast from whatever reference you already hold:
```java
WhydahApplicationSession was = WhydahApplicationSession.getInstance(sts, appCred);
((WhydahApplicationSession3) was).reportThreatSignal(b -> b.withText("...").withSource("..."));
```

## WhydahApplicationSessionOld: dead code, not a migration target

`WhydahApplicationSessionOld` (`session/WhydahApplicationSessionOld.java`, 674
lines) is a pre-interface-refactor, self-contained singleton implementation with its
own `getInstance(...)` statics and its own scheduler threads. It is **not referenced
anywhere else in `src/main` or `src/test`** (verified with
`grep -rl WhydahApplicationSessionOld src`, which only finds the file itself) and has
no `@Deprecated` annotation or javadoc pointer to a replacement — it's simply dead
code left in place, most likely as a working reference for the behavior the
interface-based `DefaultWhydahApplicationSession` had to reproduce. Do not build
new code against it, and don't assume its presence implies it's a safe "old stable"
fallback — nothing in the SDK's own test suite exercises it anymore.

## Quick decision rule

- **New code, no constraints**: pick track 2 everywhere —
  `WhydahApplicationSession2.getInstance(...)`, `WhydahUserSession2`, `WhydahUtil2`.
- **Touching existing code already on `WhydahApplicationSession`/`WhydahUtil`**:
  stay on track 1 unless you're deliberately migrating the whole call chain — don't
  half-migrate, since `WhydahUserSession2`/`WhydahUtil2` won't accept a track-1
  reference.
- **Need lambda-style threat signals**: cast your existing reference to
  `WhydahApplicationSession3`; don't look for a `WAS3.getInstance(...)`, it doesn't
  exist.
- **Never**: write new code against `WhydahApplicationSessionOld`.
