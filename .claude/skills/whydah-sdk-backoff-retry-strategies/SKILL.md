---
name: whydah-sdk-backoff-retry-strategies
description: Explains the net.whydah.sso.util.backoff package (BackOff, BackOffExecution, FixedBackOff, ExponentialBackOff, JitteryExponentialBackOff) and how DefaultWhydahApplicationSession.renewWAS() layers three independent BackOffExecution instances on top of Hystrix-wrapped STS calls that have no retry logic of their own. Use when touching application-session renewal/logon retry timing, tuning how fast a stuck app reconnects to STS, or explaining why a renewal loop keeps slowing down (or suddenly speeds back up) after STS errors.
---

# util.backoff and how it layers under Hystrix in session renewal

`src/main/java/net/whydah/sso/util/backoff/` is a small, self-contained retry-timing
library (lifted from Spring's `org.springframework.util.backoff`, same Apache-2.0
header and `@author Stephane Nicoll`/`@since 4.1` javadoc, just repackaged under
`net.whydah.sso`). It has nothing to do with Hystrix and Hystrix knows nothing about
it — it's pure caller-side pacing logic that `DefaultWhydahApplicationSession` wraps
*around* the Hystrix commands documented elsewhere in this repo's skills.

## The types

- `BackOff` — one method, `start()`, returns a fresh `BackOffExecution`.
- `BackOffExecution` — one method, `nextBackOff()`, returns millis to wait, or the
  constant `STOP = -1` to mean "give up". Implementations are explicitly **not
  thread-safe** (javadoc on the interface) — each `BackOffExecution` is meant to be
  used by one caller/thread for the lifetime of one retry loop, never shared.
- `FixedBackOff` — constant interval (default 5000ms), optional `maxAttempts`
  (default `Long.MAX_VALUE`, i.e. unlimited). **Not used anywhere in `src/main`** —
  only `ExponentialBackOff`/`JitteryExponentialBackOff` are actually wired up in this
  SDK.
- `ExponentialBackOff` — `initialInterval` (default 2000ms) × `multiplier` (default
  1.5) each attempt, capped at `maxInterval` (default 30000ms), gives up once
  `maxElapsedTime` (default `Long.MAX_VALUE`, i.e. never) is exceeded.
- `JitteryExponentialBackOff extends ExponentialBackOff` — overrides
  `computeNextInterval()` to add a random offset in `[-jitterRange, +jitterRange)` on
  top of the stable exponential value. The jitter is self-clamping:
  `effectiveJitterRange = min(jitterRange, stableInterval / 2)` — jitter can never
  flip the sign of the backoff or exceed half the base interval, even if you pass a
  huge `jitterRange` on a small initial interval.

This package has its own isolated test coverage: `ExponentialBackOffTest` (in
`src/test/java/net/whydah/sso/util/backoff/`) asserts the exact stable-sequence total
(1000ms initial, ×1.5, N=20 attempts, capped at 60000 → sums to `710966`), and the
jittery variant is asserted to land within `± N * jitterRange` of that same stable
total.

## Three independent `BackOffExecution`s, three different jobs — all in `DefaultWhydahApplicationSession`

Everything lives in `renewWAS()` and `doRenewSessionTask()`
(`src/main/java/net/whydah/sso/session/DefaultWhydahApplicationSession.java`). There
is exactly one persistent backoff and two throwaway ones, and they are easy to
conflate because all three are `JitteryExponentialBackOff` instances created with
different constructor args for genuinely different purposes.

### 1. `renewBackoffRef` — paces the *outer scheduler loop itself*, not a single HTTP call

```java
private final AtomicReference<BackOffExecution> renewBackoffRef = new AtomicReference<>();
```

`doRenewSessionTask()` is what `renew_scheduler` re-schedules itself with on every
iteration (lines ~212-232). Its `finally` block decides the delay until the *next*
scheduled run:

```java
int waitTimeMs = applicationSessionCheckIntervalInSeconds * 1000;
BackOffExecution backOffExecution = renewBackoffRef.get();
if (backOffExecution != null) {
    waitTimeMs = (int) backOffExecution.nextBackOff();
}
renew_scheduler.schedule(this::doRenewSessionTask, waitTimeMs, TimeUnit.MILLISECONDS);
```

So normally the renew loop just ticks at the fixed configured interval. But inside
`renewWAS()`, when `hasActiveSession()` is false and `logOnApp()` also fails, a
`JitteryExponentialBackOff` is lazily created **once** and stashed in
`renewBackoffRef` (only if it's still `null` — it is *not* recreated on every failed
attempt):

```java
JitteryExponentialBackOff jitteryExponentialBackOff = new JitteryExponentialBackOff(
    Math.round(1000 * applicationSessionCheckIntervalInSeconds * Math.E), Math.E, 30_000);
jitteryExponentialBackOff.setMaxInterval(
    Math.min(15 * 60 * 1000, 90 * applicationSessionCheckIntervalInSeconds * 1000)); // at most 15 min
```

From that point on, every subsequent scheduled tick calls `nextBackOff()` on this
*same* execution object, so the loop's own re-scheduling delay grows exponentially
(×e ≈ 2.718 per tick, jittered ±30s) while the app stays logged out — capped at 15
minutes or `90×checkInterval`, whichever is smaller. The moment `logOnApp()`
succeeds again, `renewBackoffRef.set(null)` resets it, and the loop snaps back to the
plain fixed `applicationSessionCheckIntervalInSeconds` cadence. **This is the only
one of the three backoffs that survives across scheduler ticks** — the other two are
local variables, recreated fresh every time `renewWAS()` runs.

### 2 & 3. Two fresh, method-local backoffs inside the "extend session" retry loop

When there *is* an active session but it expires before the next scheduled check,
`renewWAS()` runs its own bounded retry loop (`for (int n = 0; n < 5; n++)`) and
creates two brand-new `JitteryExponentialBackOff`s on every call — these do not
persist between invocations of `renewWAS()`:

```java
JitteryExponentialBackOff extendSessionBackoff = new JitteryExponentialBackOff(3_000, 1.5, 1000);
extendSessionBackoff.setMaxInterval(10_000);
BackOffExecution extendSessionBackoffExecution = extendSessionBackoff.start();

JitteryExponentialBackOff renewAttemptBackoff = new JitteryExponentialBackOff(1_000, 2, 200);
renewAttemptBackoff.setMaxInterval(10_000);
BackOffExecution renewAttemptBackOffExecution = renewAttemptBackoff.start();
```

They are used completely differently inside the loop body:

- `extendSessionBackoffExecution.nextBackOff()` is **not a sleep** — it's passed as
  the HTTP *timeout* argument into the call itself: `WhydahUtil.extendApplicationSession(
  sts, getActiveApplicationTokenId(), (int) extendSessionBackoffExecution.nextBackOff())`.
  Each retry gets a progressively longer allowed timeout for the underlying
  `CommandRenewApplicationSession`, on the theory that a flaky/slow STS might just
  need more time on later attempts (the comment in the source even says "Wait a bit
  longer on retries").
- `renewAttemptBackOffExecution.nextBackOff()` **is** a real sleep, at the bottom of
  the loop: `Thread.sleep(renewAttemptBackOffExecution.nextBackOff())`. This is the
  pause *between* attempts n and n+1.

So in one loop body, two different `BackOffExecution`s with two different growth
rates feed two unrelated knobs (per-attempt network timeout vs. inter-attempt sleep)
— reading only one of them gives you half the retry picture.

## How this layers under Hystrix — Hystrix does not retry at all

`CommandRenewApplicationSession` and `CommandLogonApplication` both extend
`BaseHttpPostHystrixCommand<String>`
(`src/main/java/net/whydah/sso/commands/baseclasses/BaseHttpPostHystrixCommand.java`).
Reading that base class: `run()` makes exactly **one** HTTP call via
`doPostCommand()`. There is no retry inside the Hystrix command — `getFallback()`
just logs a warning and returns `null` (line ~194-197). Hystrix's own job here is
strictly single-shot: enforce `withExecutionTimeoutInMilliseconds(hystrixExecutionTimeOut)`
on that one call, isolate it on the `STSApplicationAuthGroup` thread pool
(`core=10`, queue sizes set twice back-to-back in the static initializer — `withMaxQueueSize(1000)`
immediately overwritten by `withMaxQueueSize(10000)`, so the first call is dead code),
and short-circuit to the no-op fallback if the breaker is open — it never re-attempts
the call itself.

All multi-attempt behavior — "try again", "wait longer between tries", "give this
attempt a longer timeout" — is therefore implemented entirely in
`DefaultWhydahApplicationSession`, one Hystrix-command-construction-and-execute per
attempt, using `util.backoff` to decide the pacing. Concretely:

- `extendSessionBackoffExecution.nextBackOff()` becomes the `millisecondswait`
  constructor arg of a **new** `CommandRenewApplicationSession(tokenServiceUri,
  applicationTokenId, millisecondswait)` on every loop iteration (via
  `WhydahUtil.extendApplicationSession(..., millisecondswait)` →
  `CommandRenewApplicationSession`'s own `DEFAULT_TIMEOUT = 6000` is only used when no
  explicit timeout is passed). Each retry is a **brand-new** `HystrixCommand`
  instance — Hystrix has no memory of the previous attempt at all; it's the backoff
  object in the caller that remembers "this is attempt N" and grows the timeout
  accordingly.
- Note `CommandLogonApplication` has a `retryCnt` field (`int retryCnt = 0;`,
  line 16) that is **never read or incremented anywhere in the class** — a leftover
  from what looks like an abandoned attempt to put retry counting inside the Hystrix
  command itself, before the actual retry/backoff logic moved up into
  `DefaultWhydahApplicationSession`. Don't assume `CommandLogonApplication` retries
  on its own because of that field — it doesn't.

## Practical implications

- If you need to change how aggressively this SDK reconnects after an STS outage,
  the knob is in `DefaultWhydahApplicationSession.renewWAS()`/`doRenewSessionTask()`,
  not in any Hystrix command or `HystrixCommandProperties` setter — none of the
  Hystrix base classes expose retry/backoff configuration at all.
- A `BackOffExecution` is stateful and single-use per retry episode. If you add a new
  retry loop elsewhere in the SDK, don't share one `BackOffExecution` across unrelated
  concerns (timeout sizing vs. sleep pacing) the way the existing code deliberately
  keeps them separate — and don't reuse one across threads (not thread-safe).
- `renewBackoffRef` is the one piece of backoff state that's long-lived
  (`AtomicReference` on the session instance); the other two are always fresh per
  `renewWAS()` call. If you're debugging why the renew loop seems "stuck" at a long
  interval, check whether `renewBackoffRef` ever got reset to `null` by a successful
  `logOnApp()` — if logon keeps failing, this reference keeps growing until it hits
  its `maxInterval` cap and stays there.
