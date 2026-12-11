---
name: whydah-sdk-internal-uib-commands-not-public-api
description: Explains that the three classes under net.whydah.sso.internal.commands.uib.* (CommandAuthenticateApplicationUAS, CommandChangeUserPasswordUsingToken, CommandResetUserPasswordUAS) are public Java classes with no package-private or module boundary stopping a consumer app from instantiating them, but they exist only so UAS can call into UIB on its own behalf — this SDK ships no facade, service class, or test that calls them as a supported consumer-facing flow. Use when writing or reviewing code that imports anything from net.whydah.sso.internal.commands.uib, when an IDE autocomplete surfaces "ResetUserPassword" or "ChangeUserPassword" while looking for a password-reset API in this SDK, or when explaining why there is no public password-change/reset command in Whydah-Java-SDK.
---

# `internal.commands.uib.*`: public classes, UAS-only callers

Three classes live under `net.whydah.sso.internal.commands.uib`, and that whole
sub-package is exactly these three — nothing else is in `net.whydah.sso.internal`:

- `src/main/java/net/whydah/sso/internal/commands/uib/adminapi/application/CommandAuthenticateApplicationUAS.java`
- `src/main/java/net/whydah/sso/internal/commands/uib/userauth/CommandChangeUserPasswordUsingToken.java`
- `src/main/java/net/whydah/sso/internal/commands/uib/userauth/CommandResetUserPasswordUAS.java`

All three are `public class ... extends BaseHttpPostHystrixCommand<String>` — nothing in
the language stops a consumer app from `new`-ing one up and calling `.execute()`. The
package name `internal` is the *only* signal that they're not meant for that. There is
no `module-info.java`, no package-private constructor, no `@Deprecated`/`@ApiStatus`
annotation marking the boundary.

## Why these specifically, and what they actually do

Each one talks **directly to UIB** (`uibUri`/`whydahServiceUri`), using an
*application* token, to perform an action on behalf of a user — the kind of call UAS
(the auth server) makes into UIB after it has already authenticated the end user some
other way, not a call a UIB/UAS-external SDK consumer has any standing to make:

- `CommandAuthenticateApplicationUAS` — javadoc says outright: *"Used by UAS to
  autenticate application against UIB."* Posts `appCredentialXml` to
  `{appTokenId}/application/auth` under Hystrix group `UIBApplicationAdminGroup`.
- `CommandResetUserPasswordUAS` — posts to `{appTokenId}/user/{uid}/reset_password`
  under Hystrix group `SSOAUserAuthGroup`. No user credential or user token is involved
  at all — just an application token and a raw `uid`.
- `CommandChangeUserPasswordUsingToken` — posts a JSON body to
  `{appTokenId}/user/{uid}/change_password` with `changePasswordToken` as a query
  param, same `SSOAUserAuthGroup` group.

The `"UIBApplicationAdminGroup"` / `"SSOAUserAuthGroup"` strings are **not** an
authorization or role check — that constructor argument is just the Hystrix
`HystrixCommandGroupKey` (thread-pool/circuit-breaker grouping; see
`BaseHttpPostHystrixCommand`'s `init()`). Don't read the group name as a permission
gate: nothing in these classes verifies the caller is actually UAS. The only thing
enforcing "UAS-only" is that UIB's own endpoint-side access control is expected to
require an application token with admin-level trust that ordinary SDK-consuming apps
won't have — this SDK has no code that checks that, so a misuse here fails at UIB, not
here.

## There is no supported replacement for password reset/change in this SDK

Unlike other internal-vs-public pairs, there isn't a public sibling to redirect to.
`src/main/java/net/whydah/sso/commands/userauth/` (the public, non-`internal`
package) has no `*Password*` command at all — just token/session commands
(`CommandLogonUserByUserCredential`, `CommandValidateUserTokenId`,
`CommandRefreshUserToken`, etc.). If you're looking for "how does an SDK consumer
reset or change a user's password," the honest answer is: **not through this SDK** —
that flow belongs to UAS/UIB's own HTTP surface, not to a command a consuming
application is meant to call directly.

## Confirming evidence these aren't a live consumer-facing path

- Repo-wide `grep` for all three class names turns up only: the classes' own files,
  and a single test, `src/test/java/net/whydah/sso/commands/userauth/CommandChangeUserPasswordUsingTokenTest.java`.
- That test doesn't even call `CommandChangeUserPasswordUsingToken` — the one line that
  would (`new CommandChangeUserPasswordUsingToken(...).execute()`) is commented out.
  Nothing anywhere in `src/main` wraps or calls any of the three.

## What to do instead

- If you're writing SDK-consumer code and your IDE's autocomplete surfaces one of
  these three under `internal.commands.uib`, that's a sign you're looking in the wrong
  package — look in `net.whydah.sso.commands.*` (non-`internal`) for the supported
  command for your use case, or confirm the flow you want genuinely has no SDK-level
  entry point.
- If you're implementing something inside UAS itself that legitimately needs to call
  UIB this way, that's the one context these classes exist for — but double check
  you're not building a new UAS-only code path for a feature a consuming app triggered,
  which would blur the boundary further.
- Don't use the Hystrix group key string (`"UIBApplicationAdminGroup"` /
  `"SSOAUserAuthGroup"`) as evidence of an access-control check — it isn't one.
