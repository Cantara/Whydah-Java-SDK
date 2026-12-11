---
name: whydah-sdk-ssl-trust-and-application-mode
description: Explains SSLTool and ApplicationMode (PROD/DEV/TEST/TEST_LOCALHOST) in Whydah-Java-SDK — how non-PROD modes install a JVM-wide all-trusting TrustManager/HostnameVerifier via HttpsURLConnection.setDefault*, and how SSLTool.ensureSslCertIsInKeystore writes bundled CA certs (src/main/resources/ca.crt, sub.class1-4.server.ca.crt) directly into the running JVM's shared cacerts keystore file on disk. Use this when debugging TLS/certificate errors in SDK-based tests or services, when code calls SSLTool or checks ApplicationMode, or before changing either class.
---

# SSLTool and ApplicationMode

Two small, dangerous classes in `net.whydah.sso`: `util/SSLTool.java` and `config/ApplicationMode.java`.
They're independent of the Hystrix command/session machinery covered in `whydah-sdk-development` — this
is purely about how the SDK (ab)uses TLS trust and a global JVM keystore file.

## ApplicationMode: how the mode is read

`ApplicationMode.getApplicationMode()` (in `net.whydah.sso.config.ApplicationMode`):

- Reads system property `IAM_MODE` first, falls back to env var `IAM_MODE`.
- If neither is set: prints to `System.err` and calls `System.exit(4)` — **kills the JVM**, no exception thrown.
- If the value isn't one of `PROD`, `TEST`, `TEST_LOCALHOST`, `DEV`: prints and `System.exit(5)`.
- Otherwise returns the string as-is (it's a `String`, not an enum).

Gotcha: any code path that calls `ApplicationMode.getApplicationMode()` before `IAM_MODE` is set will
silently terminate the process. `SystemTestBaseConfig` works around this with
`System.setProperty("IAM_MODE", "TEST")` before anything else runs.

Note `TEST` is a valid mode value but `SSLTool.configureCertificateValidation()` (below) has **no branch
for `TEST`** — only `PROD`, `DEV`, `TEST_LOCALHOST` are handled there. Running in plain `TEST` mode through
`configureCertificateValidation()` leaves default JVM cert validation untouched (whether that's intended
isn't documented).

## SSLTool: disabling certificate validation

`SSLTool.disableCertificateValidation()`:

- No-ops with a `log.warn` if `ApplicationMode.getApplicationMode()` is `PROD` — this is the only
  production guard anywhere in the class.
- Otherwise installs a `TrustManager[]` that accepts every certificate chain and a `HostnameVerifier`
  that returns `true` unconditionally, then calls:
  - `HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory())`
  - `HttpsURLConnection.setDefaultHostnameVerifier(hv)`

These are **JVM-process-wide statics**, not scoped to one client/connection. Any code in the same JVM —
including unrelated HTTPS calls from other libraries — stops validating certs and hostnames after this
runs. There's no way to re-enable validation afterward except restarting the JVM; there is no
`enableCertificateValidation()`.

`SSLTool.configureCertificateValidation()` is a thin wrapper that calls `disableCertificateValidation()`
for `DEV` and `TEST_LOCALHOST` and does nothing for `PROD`. In practice almost nothing calls
`configureCertificateValidation()` directly — real callers (`SystemTestBaseConfig`,
`BaseCRMCustomerTest`) call `SSLTool.disableCertificateValidation()` directly, which means **the
PROD-mode guard is the only thing standing between this and disabling TLS validation globally** — there's
no separate opt-in flag.

`SSLTool.isCertificateCheckDisabled()` just checks `sc != null` — it's `true` after
`disableCertificateValidation()` has run once, with no way to go back to `false`.

## SSLTool: writing CA certs into the shared JRE cacerts file

`SSLTool.ensureSslCertIsInKeystore(alias, InputStream)` and the overload
`ensureSslCertIsInKeystore(alias)` (lookup-only, no stream) both resolve the keystore as:

```java
private static final String CACERTS_PATH = "/lib/security/cacerts";
private static final String CACERTS_PASSWORD = "changeit";
final File cacertsFile = new File(System.getProperty("java.home") + CACERTS_PATH);
```

This is **not a project-local file** — it's the JVM's own shared `cacerts` keystore
(`$JAVA_HOME/lib/security/cacerts`), opened with the well-known default password `changeit`. If the
certificate isn't already present (`cacerts.getCertificateAlias(cert) == null`), the method **writes the
updated keystore back to that same file on disk** (`cacerts.store(cacertsOs, ...)`). This mutates a file
shared by every JVM process that points at that `java.home` — not just the current process's in-memory
trust store. Effects persist across JVM restarts and can affect other applications using the same JDK
install. This typically requires write permission on the JDK install directory, so it fails (or silently
no-ops, see below) under a read-only/root-owned JDK.

Bundled certs living in `src/main/resources/` (confirmed present): `ca.crt`, `sub.class1.server.ca.crt`,
`sub.class2.server.ca.crt`, `sub.class3.server.ca.crt`, `sub.class4.server.ca.crt` (one file per StartSSL
sub-CA class, not a single "sub.class1-4" file).

### These certs are NOT loaded automatically

`SSLTool` has a private `readCertificates()` method that loads all five resources above via
`loadFromClasspath`/`loadFromFile` and feeds them to `ensureSslCertIsInKeystore`. It is **dead code** —
its only call site is commented out in the static initializer:

```java
static {
    // readCertificates();
}
```

So nothing in the SDK imports these certs into the keystore on its own. The only place that actually
exercises this path is the test
`src/test/java/net/whydah/sso/util/ImportStartSSLCertificatesTest.java#testImportCACert`, which reads each
resource file explicitly from `./src/main/resources/...` and calls `ensureSslCertIsInKeystore(alias, is)`
per cert, under aliases like `"resources/startssl-ca"`, `"startssl-sub.class1"` … `"startssl-sub.class4"`.
If you need these CA certs actually trusted by a JVM, you must call `ensureSslCertIsInKeystore` yourself
(or run that test) — importing the SDK does nothing by itself.

### Swallowed exceptions / resource-leak traps

- `ensureSslCertIsInKeystore(alias, InputStream)` catches `IOException` with an **empty catch block** —
  a failure to read/write the keystore is silently dropped, so "did my cert get added" has to be checked
  with the other overload, `ensureSslCertIsInKeystore(alias)` (which re-opens and scans `cacerts` for the
  alias).
- Both `loadFromClasspath` and `loadFromFile` (private helpers backing `readCertificates()`) call
  `is.close()` in a `finally` block without a null check. If `getClassLoader().getResourceAsStream(...)`
  returns `null` (resource missing from classpath) or the `FileInputStream` constructor throws, `is` is
  `null` and the `finally` throws `NullPointerException`, masking whatever exception (or non-exception —
  classpath miss isn't even an exception) triggered it. Same shape of bug in
  `ensureSslCertIsInKeystore(alias, InputStream)`'s `finally { cacertsIs.close(); }` if the keystore file
  lookup throws before `cacertsIs` is assigned.
- `disableCertificateValidation()`'s `try { ... } catch (Exception e) {}` around the `SSLContext` setup
  is also an empty catch — if cert-validation disabling itself fails, you get no log line and
  `TRUSTED_FACTORY`/`sc` may be left partially initialized.

## Where this is actually invoked today

Production code paths never call `disableCertificateValidation()` — only test scaffolding does:
`SystemTestBaseConfig` (sets `IAM_MODE=TEST` then calls it unconditionally in setup, and again in several
`logOnSystemTest*` helper methods) and `BaseCRMCustomerTest`. The CRM extension commands
(`CommandCreateCRMCustomerProfileImage`, `CommandGetCRMCustomerProfileImage`,
`CommandUpdateCRMCustomerProfileImage`) have `SSLTool.isCertificateCheckDisabled()` / `SSLTool.sc` usage
present but **commented out** — so even the one production-code integration point is currently inert.

## Practical implications when debugging

- If HTTPS calls elsewhere in the same test JVM are unexpectedly trusting bad/self-signed certs, check
  whether any test base class in this run called `SSLTool.disableCertificateValidation()` — it affects
  the whole JVM, not just the test that called it.
- If a cert-trust problem persists after a code/config fix, remember `ensureSslCertIsInKeystore` may have
  already written a bad or stale entry into `$JAVA_HOME/lib/security/cacerts` on a previous run — that
  mutation outlives the JVM process and the test run. Check `keytool -list -keystore
  $JAVA_HOME/lib/security/cacerts -storepass changeit` for unexpected `startssl-*` aliases.
- Setting `IAM_MODE` to anything other than `PROD`/`TEST`/`TEST_LOCALHOST`/`DEV`, or leaving it unset,
  doesn't throw — it kills the JVM via `System.exit()`. A CI job or test runner that "just hangs/dies with
  no stack trace" may be hitting this.
