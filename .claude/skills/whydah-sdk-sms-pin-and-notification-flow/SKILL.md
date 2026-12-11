---
name: whydah-sdk-sms-pin-and-notification-flow
description: Documents the generate-PIN -> send-via-SMS -> user-submits-PIN -> CommandLogonUserByPhoneNumberPin login sequence in Whydah-Java-SDK's net.whydah.sso.commands.userauth package, the two differently-named-but-easy-to-confuse SMS-PIN commands (CommandGenerateAndSendSmsPin vs CommandSendSmsPin), the CommandReceiveASmsDotComResponseParser third-party test helper, and the scheduled mail/SMS commands that hit different base service URIs. Use before wiring phone-number/PIN login, before touching anything in commands/userauth or commands/extras related to SMS or scheduled notifications, or when debugging why a scheduled-mail or scheduled-SMS call 404s against the wrong service.
---

# SMS PIN login and notification-command flow

Covers the real login-by-phone-number-PIN sequence and the adjacent SMS/mail
commands in `net.whydah.sso.commands.userauth` and `net.whydah.sso.commands.extras`.
The existing `whydah-sdk-development` skill only lists these classes by name
(`commands.extras -- SMS sending, scheduled mail`); this skill documents the actual
call order, endpoint paths, and the gotchas found by reading the source.

## The login sequence (3 commands, 2 different flavors of "send PIN")

```
1. CommandGenerateAndSendSmsPin   -- server generates the PIN, SDK caller never sees it
      -- OR --
   CommandSendSmsPin              -- caller already has a PIN, SDK just asks STS to SMS it
2. (user receives SMS, types PIN into the app)
3. CommandLogonUserByPhoneNumberPin -- exchanges phoneNo + pin for a user token
```

All three live in `src/main/java/net/whydah/sso/commands/userauth/` and post to the
**token service** (STS) URI, not UAS.

### Step 1a: `CommandGenerateAndSendSmsPin`

- Endpoint: `POST {tokenServiceUri}/user/{myAppTokenId}/generate_pin_and_send_sms_pin`
- Form params: `phoneNo` only.
- Returns `Boolean` (`BaseHttpPostHystrixCommandForBooleanType`): `true` on HTTP 200,
  `false` on anything else or on failure — there is no way to get the actual PIN back
  through this command. STS owns PIN generation and storage server-side.
- Three constructors; the one taking `appTokenXml` is `@Deprecated` — prefer
  `CommandGenerateAndSendSmsPin(tokenServiceUri, applicationTokenId, phoneNo)`.

### Step 1b: `CommandSendSmsPin` (different contract, confusingly similar name)

- Endpoint: `POST {tokenServiceUri}/user/{myAppTokenId}/send_sms_pin`
- Form params: `phoneNo` **and** `smsPin` (a `pin` you already generated/chose
  client-side) — the inverse of `CommandGenerateAndSendSmsPin`, which never takes a
  pin argument. Marked `//TODO:make test` in source; the only exercise of it is
  `CommandLogonUserByPinTest`, which calls `config.generatePin()` itself (a 4-digit
  zero-padded string, see below) rather than relying on STS-side generation.
- Still a `Boolean` command — `true`/`false`, no PIN echoed back.

**Don't mix these up**: picking the wrong one either sends a PIN the SDK made up
(`CommandSendSmsPin`, fine if you manage PIN state yourself) or silently drops any
`pin` value you tried to pass (`CommandGenerateAndSendSmsPin` has no pin parameter at
all — STS decides).

### Step 2: `CommandLogonUserByPhoneNumberPin`

- Endpoint: `POST {tokenServiceUri}/user/{myAppTokenId}/{userticket}/get_usertoken_by_pin_and_logon_user`
  — note the ticket is a **path segment**, not a form param.
- Form params: `apptoken` (full app token XML, not just the ID), `adminUserTokenId`,
  `pin`, `phoneno` (lowercase, unlike the `phoneNo` used by the two commands above).
- Requires a valid `adminUserTokenId` (`UserTokenId.isValid(...)`) in addition to the
  app token — this is a 3-legged call (app + admin user + target phone/pin), not just
  app-to-STS.
- Sanity checks on construction only `log.warn` — one warning fires when `phoneNo.length()`
  is outside 7-16 chars, a second when `pin.length() > 7` **or** `phoneNo.length() < 3`.
  That second check is actually a copy-paste bug in the source: it re-checks `phoneNo`'s
  length instead of `pin`'s for the lower bound (and logs `phoneNo`, not `pin`, as the
  "illegal pin code"), so a too-short `pin` (e.g. `"1"`) is never flagged by this guard at
  all — only an overly long one (`>7` chars) is. Either way, none of this **throws or
  blocks the call**, so malformed input still reaches the wire.
- `dealWithFailedResponse` retries **once** automatically on any non-403 failure
  (`retryCnt < 1`), then gives up and returns `null`. A caller checking for `null` vs.
  an exception should know a transient failure already got one silent retry before
  surfacing.
- Returns the user token XML directly as a `String` (`BaseHttpPostHystrixCommand<String>`,
  not the `Boolean` base used by the send-PIN commands).

Real usage example — `CommandLogonUserByPinTest`
(`src/test/java/net/whydah/sso/commands/userauth/CommandLogonUserByPinTest.java`):
```java
String pin = config.generatePin();                       // 4-digit zero-padded, e.g. "0042"
new CommandSendSmsPin(tokenServiceUri, appTokenId, appTokenXml, phoneNo, pin).execute();
String userTokenXML = new CommandLogonUserByPhoneNumberPin(
        tokenServiceUri, appTokenId, appTokenXml, adminUserToken.getUserTokenId(),
        phoneNo, pin, ticket).execute();
```
`SystemTestBaseConfig.generatePin()` (`src/test/java/net/whydah/sso/util/SystemTestBaseConfig.java:239`)
is just `new Random().nextInt(10000)` formatted `"0000"` — confirms the PIN format STS
expects is a 4-digit numeric string, matching the 4-char check in the third-party
parser below.

## Third-party SMS-receiving test helper: `CommandReceiveASmsDotComResponseParser`

`src/main/java/net/whydah/sso/commands/extras/CommandReceiveASmsDotComResponseParser.java`
is not a Whydah endpoint at all — it's an SDK-bundled client for the public
**receive-a-sms.com** throwaway-number service, used to pull a real SMS PIN back out
during end-to-end testing (no mocking of the phone leg).

- Target: hardcoded `https://receive-a-sms.com/scripts/employee-grid-dataNORWAY1.php`
  (a DataTables-backed grid endpoint on a third-party site, not Whydah infra).
- Request shape is a full DataTables server-side-processing payload (`draw`,
  `columns[0..2][...]`, `order[0][...]`, `start`, `length`) with the search term you
  pass in wired into `search[value]`.
- Response parsing (`dealWithResponse`) walks `$.data` and returns the **first row
  where column index 1 ("from") equals `"INN"` and column index 2 ("msg") has length
  exactly 4** — i.e. it's specifically hunting for a 4-digit PIN sent from a sender
  labeled `INN`. Anything else in the inbox is ignored; if no row matches both
  conditions it returns `null`, not an exception.
- Fragile by construction: the column interpretation, the `"INN"` sender filter, and
  the NORWAY-specific PHP script name are all third-party implementation details with
  no contract, not something Whydah controls or versions.

## Scheduled mail/SMS: two commands that hit *different base services*

Both live in `commands/extras` and look like a matched pair, but target different
Whydah services — easy to get wrong when copy-pasting one to build the other:

| Command | Base URI | Target path |
|---|---|---|
| `CommandSendScheduledMail` | **`userAdminServiceUri`** (UAS) | `{myAppTokenId}/send_scheduled_email` |
| `CommandSendScheduledSms` | **`tokenServiceUri`** (STS) | `user/{myAppTokenId}/send_scheduled_sms` |

Confirmed from the system tests themselves:
- `CommandSendScheduledMailTest` constructs with `config.userAdminServiceUri`.
- `CommandSendScheduledSMSTest` constructs with `config.tokenServiceUri`.

`CommandSendScheduledMail` additionally has a template-based constructor overload
(`templateName` + `templateParamsJson`) alongside the plain `subject`/`msg` one; both
end up populating the same form map (`templateName`/`templateParams` are simply
`null` when using the plain overload, and vice versa for `emailMessage`). There's also
a `@Deprecated` constructor that takes `appTokenXml` directly — the non-deprecated
overloads pass `null` for the app token XML and rely on `myAppTokenId` alone.

Both `CommandSendScheduledMail` and `CommandSendScheduledSms` are `Boolean` commands
(`BaseHttpPostHystrixCommandForBooleanType`) and both tests are `@Ignore`d system
tests gated on `config.isSystemTestEnabled()` — there is no unit-level coverage of the
actual request/response wiring, only opt-in integration tests against a live stack.
