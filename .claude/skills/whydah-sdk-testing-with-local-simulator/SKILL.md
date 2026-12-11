---
name: whydah-sdk-testing-with-local-simulator
description: Explains the two test-isolation mechanisms in Whydah-Java-SDK's test suite — the in-process WhydahSimulator (an embedded Spark server that fakes STS/UAS endpoints) and the SystemTestUtil.noLocalWhydahRunning() port-9998 socket check that gates tests needing a real Whydah. Use when adding or debugging a test for DefaultWhydahApplicationSession/WhydahApplicationSession, when a test hangs or silently does nothing because no local Whydah is reachable, or when deciding whether a new test should fake STS in-process or skip against a real server.
---

# Testing against a fake or real Whydah: WhydahSimulator vs. SystemTestUtil

This SDK's test suite has two unrelated mechanisms for dealing with "we need an STS/UAS
to talk to" — don't confuse them, they solve different problems.

## Mechanism 1: WhydahSimulator — embedded fake STS, fully self-contained

`src/test/java/net/whydah/sso/simulator/WhydahSimulator.java` is a test-only class
(package `net.whydah.sso.simulator`, lives under `src/test/java`, **not** part of the
shipped SDK jar) that spins up a real embedded Spark server on a random port
(`Spark.port(0)`) and fakes just enough of the STS/UAS surface to drive
`DefaultWhydahApplicationSession`:

- `POST /sts/logon` — the only route with real logic. Parses the posted
  `applicationcredential` XML, builds an `ApplicationToken` with a fresh UUID and a
  24-hour expiry, and returns it as XML. Can be made to always fail
  (`withApplicationLogonAlwaysFailing(true)`) or to assert a logon-count ceiling
  (`withMaxNumberOfAllowedLogons(n)` — exceeding it pushes a `RuntimeException` onto an
  internal error list and counts down `firstErrorCountDownLatch`).
- `renew_applicationtoken`, `get_application_key`, `validate`, `threat/.../signal`,
  `uas/.../applications` — all stubbed to return `""`. If you need one of these to
  return something realistic, you have to add that logic yourself; today only the
  logon flow is faked.

Construct it with `WhydahSimulator.builder()...build()`, then use
`createNewSession(Consumer<DefaultWhydahApplicationSession.Builder>)` to get a session
wired to `sts()`/`uas()` (both `http://localhost:<random-port>/...`) with a baked-in
default credential (`"myappid"`/`"MyApplication"`/`"my-app-s3cr3t"`) — the consumer lets
you override anything on the builder, most commonly
`withApplicationSessionCheckIntervalInSeconds(1)` to make the renew loop fast enough to
assert on in a few seconds instead of the production default of 10s
(`DefaultWhydahApplicationSession.Builder.DEFAULT_APPLICATION_SESSION_CHECK_INTERVAL_IN_SECONDS`).

To assert "no bug fired during a window" without a fixed `Thread.sleep` + manual check,
use `expectPeriodWithoutAnyErrors(timeout, unit)` — it blocks until either the timeout
elapses (success) or an error was recorded (then it `Assert.fail()`s with the first
error). See the two real usages in
`src/test/java/net/whydah/sso/session/DefaultWhydahApplicationSessionTest.java`:

```java
try (WhydahSimulator simulator = WhydahSimulator.builder()
        .withMaxNumberOfAllowedLogons(1)
        .build()) {
    WhydahApplicationSession3 was = simulator.createNewSession(
            builder -> builder.withApplicationSessionCheckIntervalInSeconds(1));
    assertTrue(was.hasActiveSession());
    simulator.expectPeriodWithoutAnyErrors(3, TimeUnit.SECONDS);
    assertNotNull(was.getActiveApplicationTokenId());
}
```

and the backoff variant, which sets `withApplicationLogonAlwaysFailing(true)` plus a
logon ceiling of 5 and a 15s window, relying on `JitteryExponentialBackOff` to keep
retries under that ceiling (if backoff were broken you'd blow past 5 logons in 15s at
roughly 1/sec).

**Gotcha — Spark is a JVM-wide singleton.** `WhydahSimulator` calls the static
`Spark.port/init/awaitInitialization` and `close()` calls static `Spark.stop/awaitStop`.
You cannot have two `WhydahSimulator`s live at once in the same JVM fork — always use
try-with-resources (or an explicit `close()` in a `finally`) before starting another one.
The pom pins `maven-surefire-plugin` to `forkCount=1`/`reuseForks=false`, so each test
*class* gets its own JVM, but multiple `@Test` methods in the same class (as in
`DefaultWhydahApplicationSessionTest`) share one JVM and must still close the simulator
between them — the try-with-resources blocks already do this correctly, don't drop it
when adding a third test.

`spark-core` is pinned to `2.9.4` with `<scope>test</scope>` in `pom.xml` — it's only on
the test classpath, consistent with the simulator being test-only.

This mechanism needs no network access and no real Whydah anywhere — it's the right
tool when you're testing SDK-side logic (retry/backoff timing, session renewal, error
counting) and want full control over STS's responses.

## Mechanism 2: SystemTestUtil.noLocalWhydahRunning() — gate for tests needing a real Whydah

`src/test/java/net/whydah/sso/util/SystemTestUtil.java` is a one-method, no-op-free class:

```java
public static boolean noLocalWhydahRunning() {
    int port = 9998;
    try (Socket ignored = new Socket("localhost", port)) {
        return false;
    } catch (IOException ignored) {
        return true;
    }
}
```

It does nothing but attempt a raw TCP connect to `localhost:9998` (the conventional port
for a locally-running Whydah tokenservice). **Read the name carefully — it's a double
negative.** `true` means "nothing is listening" (connect failed); `false` means something
answered on 9998.

**This port has nothing to do with WhydahSimulator.** The simulator always binds an
ephemeral random port (`Spark.port(0)`); it never listens on 9998. The two mechanisms
are unrelated — one fakes STS in-process, the other probes for a real STS process.

### The usage pattern is "no-op the test body", not a JUnit skip

There's no `Assume.assumeTrue(...)` anywhere in this codebase. Every call site instead
wraps the test body in a plain `if`:

```java
// WhydahApplicationSessionTest.testTimeoutOnLocahost()
if (!SystemTestUtil.noLocalWhydahRunning()) {
    // ... real assertions against http://localhost:9998/tokenservice ...
}
```

Same pattern in `WhydahUtilTest` — both `@Before setUp()` and
`testLogOnApplicationAndUser()` independently re-check
`!SystemTestUtil.noLocalWhydahRunning()`. When no local Whydah is running, `setUp()`
leaves `adminUserTokenId` as `null`, and the `@Test` method's own guard then skips the
`assertNotNull(adminUserTokenId)` that would otherwise fail on that `null`. **If you add
a new `@Test` method to one of these classes, you must repeat the guard yourself** —
there's no shared `Assume` that skips the whole class, and a test body that forgets the
check will NPE (or hit a real network call) in an environment with no local Whydah.

The practical effect: when nothing is on port 9998 (the common case — CI, a fresh clone,
most dev boxes), these tests report as a **plain pass with zero assertions executed**,
not a skip. Don't mistake a green run of `WhydahApplicationSessionTest` or
`WhydahUtilTest` for actual coverage of the guarded code — check whether a local Whydah
was up on 9998 first.

### SystemTestBaseConfig's own check is currently dead code

`SystemTestBaseConfig`'s constructor also calls `SystemTestUtil.noLocalWhydahRunning()`,
but the branch that would act on it is commented out:

```java
setRemoteTest();
if (!SystemTestUtil.noLocalWhydahRunning()) {
    //setLocalTest();
}
```

So any test built on `SystemTestBaseConfig` (e.g. the `@Ignore`d
`testTimeoutOnSystest()` in `WhydahApplicationSessionTest`) always ends up pointed at
the real remote dev stack (`https://whydahdev.cantara.no/tokenservice/`, etc., set by
`setRemoteTest()`), never at a local one, regardless of what's running on 9998. Those
tests are additionally gated by `isSystemTestEnabled()` /
`isCRMCustomerExtensionSystemTestEnabled()`, which just return hardcoded booleans
(`systemTest = true`, `CRMCustomerExtensionSystemTest = true && systemTest`) — not env
vars — so "enabling" them means editing the source.

## Which one to reach for

- Testing SDK-internal behavior (renewal timing, backoff, error counting, builder
  wiring) deterministically and offline → **WhydahSimulator**. It's the only mechanism
  of the two that actually runs in CI/on a fresh clone.
- Writing a true end-to-end check against a real Whydah stack you happen to have running
  locally on 9998 → guard the body with `!SystemTestUtil.noLocalWhydahRunning()`, and
  remember it silently no-ops (not skips) everywhere else.
- Need the simulator to fake something beyond logon (validate, renew, threat signal,
  applications list) → `initRoutes()` only stubs those to `""` today; you'll need to add
  real behavior there yourself.
