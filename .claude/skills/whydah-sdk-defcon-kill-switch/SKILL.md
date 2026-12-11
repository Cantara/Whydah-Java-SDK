---
name: whydah-sdk-defcon-kill-switch
description: Explains that DEFCONHandler.handleDefcon() in Whydah-Java-SDK can call System.exit(1) on the embedding JVM, fired automatically from normal SDK calls via WhydahApplicationSession.updateDefcon()/setDefcon(). Use before wiring a new app onto WhydahApplicationSession/DefaultWhydahApplicationSession, before calling setMyAppDEFCONLevel(), or when debugging an unexplained JVM shutdown in a service that uses this SDK.
---

# DEFCONHandler can kill the embedding JVM

`DEFCONHandler` (`src/main/java/net/whydah/sso/session/DEFCONHandler.java`) is a tiny
static class with one real side effect: it can call `System.exit(1)` on whatever JVM
embeds the Whydah SDK. There is no other error path, no exception, no shutdown hook —
just an immediate process exit. This is distinct from the existing SDK skill, which
documents `getDefcon()`/`setDefcon()` as ordinary accessor API and never mentions that
calling them can terminate the host process.

## The mechanism

```java
// DEFCONHandler.java
private static DEFCON myAppDEFCONLevel = DEFCON.DEFCON1;   // default, JVM-wide static

public static void handleDefcon(DEFCON defcon) {
    if (DEFCON.DEFCON5 == defcon) {
        // no-op
    } else if (DEFCON.DEFCON4 == defcon) {
        if (myAppDEFCONLevel == DEFCON.DEFCON5) System.exit(1);
    } else if (DEFCON.DEFCON3 == defcon) {
        if (myAppDEFCONLevel == DEFCON.DEFCON5 || myAppDEFCONLevel == DEFCON.DEFCON4) System.exit(1);
    } else if (DEFCON.DEFCON2 == defcon) {
        if (myAppDEFCONLevel == DEFCON.DEFCON5 || myAppDEFCONLevel == DEFCON.DEFCON4 || myAppDEFCONLevel == DEFCON.DEFCON3) System.exit(1);
    } else if (DEFCON.DEFCON1 == defcon) {
        // "We are in reaaly bad shit here..." — comment only, no exit call
    }
}
```

`myAppDEFCONLevel` is set via `DEFCONHandler.setMyAppDEFCONLevel(DEFCON)` and is a
**static field shared by the whole JVM**, not per-session state. `defcon` here is the
level *reported by STS* (via the user token), not the app's own setting — the two are
compared against each other to decide whether to exit.

Note the enum itself (`net.whydah.sso.whydah.DEFCON`) is not defined in this repo; it
ships in the `Whydah-TypeLib` dependency.

### Counterintuitive gotcha: DEFCON1 (the worst level) never exits

Severity in this enum runs opposite to the real-world DEFCON scale as used here: DEFCON5
is "fine", DEFCON1 is "reaaly bad". You'd expect the worst reported level to be the one
most likely to kill the process — it's the opposite. The `DEFCON1` branch is empty; it
logs nothing and exits nothing. Only the DEFCON4/3/2 branches ever call `System.exit(1)`,
and only when the app's own configured level (`myAppDEFCONLevel`) is "more sensitive"
(closer to DEFCON5) than the reported level. If you only read the DEFCON1 comment you
might assume that's the dangerous branch; it's actually the inert one.

### Default is inert — the kill switch is opt-in, but easy to opt into accidentally

`myAppDEFCONLevel` defaults to `DEFCON1`. Since no exit branch ever matches when the
app's level is `DEFCON1`, **an app that never calls `setMyAppDEFCONLevel()` can never be
killed by this mechanism** — the kill switch is dormant until an embedder explicitly
raises the threshold with `DEFCONHandler.setMyAppDEFCONLevel(DEFCON.DEFCON5)` (or
`DEFCON4`/`DEFCON3`). The risk only materializes for apps that opt in, but the method
name (`setMyAppDEFCONLevel`) doesn't hint that doing so arms a process-killing switch.

## Where it actually fires — not just a manual call path

`handleDefcon()` isn't only reachable if an embedder calls it directly. It's wired into
the session's normal token lifecycle:

- `WhydahApplicationSession`/`DefaultWhydahApplicationSession.setDefcon(DEFCON)` calls it
  directly (`DefaultWhydahApplicationSession.java:407-413`).
- `updateDefcon(String userTokenXml)` parses the DEFCON level out of a **user token
  XML response from STS** and calls it too (`DefaultWhydahApplicationSession.java:421-437`,
  same pattern in the older `WhydahApplicationSessionOld.java:233-246`).
- `updateDefcon()` is itself called automatically, inside `BaseWhydahServiceClient`
  (e.g. `getUserToken()`, `getUserTokenByPin()`, `getUserTokenByUserTokenID()` —
  `BaseWhydahServiceClient.java:209-237`) and `BaseDevelopmentWhydahServiceClient`, right
  after almost every user-auth SDK command executes.

So in practice: once an app has called `setMyAppDEFCONLevel()` to something above
`DEFCON1`, **any ordinary user-login or token-lookup call made through the SDK** can
terminate the JVM if STS happens to report an elevated (lower-numbered) DEFCON level on
that response — not just an explicit "check defcon" call.

## What to tell an embedder

- Treat `DEFCONHandler.setMyAppDEFCONLevel()` as arming a process-kill switch, not as a
  harmless config setter. Don't call it unless the app is actually meant to self-terminate
  on an STS-reported threat condition.
- There's no hook, listener, or exception to intercept before the exit — `System.exit(1)`
  runs synchronously inside whatever SDK call triggered `updateDefcon()`. A shutdown hook
  (`Runtime.getRuntime().addShutdownHook(...)`) is the only way to run cleanup first.
- If you need defcon *visibility* without the kill behavior, read `getDefcon()` after SDK
  calls and make your own decision — don't call `setMyAppDEFCONLevel()` at all, since
  there is no supported way to get the comparison without the exit side effect attached.
- When debugging an SDK-using service that dies with no stack trace and exit code 1,
  check whether `setMyAppDEFCONLevel()` is called anywhere in that app and what DEFCON
  level STS is currently reporting for its users.
