# Whydah-Java-SDK

## Purpose
Core client library for integrating Java applications with the Whydah IAM/SSO system. Provides XML/JSON parsing of Whydah data structures, utility methods for standard API calls, session management, and client logic for SSOLoginWebApp and SecurityTokenService.

## Tech Stack
- Language: Java 21
- Framework: None (pure library)
- Build: Maven
- Key dependencies: Whydah-TypeLib, Hystrix, SLF4J

## Architecture
Foundational SDK library that all Whydah-integrated Java applications depend on. Provides `WhydahApplicationSession` and `WhydahUserSession` for automatic session renewal, `WhydahUtil` for simplified login flows, and data structure helpers from Whydah-TypeLib. The Admin SDK extends this with administrative capabilities.

## Key Entry Points
- `WhydahUtil` - Simplified login helper
- `WhydahApplicationSession` - Application session with auto-renewal
- `WhydahUserSession` - User session with role checking
- `pom.xml` - Maven coordinates: `net.whydah.sso:Whydah-Java-SDK`

## Development
```bash
# Build
mvn clean install

# Test
mvn test
```

## Domain Context
Core integration library for the Whydah IAM ecosystem. Every Java application that authenticates users or manages sessions through Whydah depends on this SDK. Foundation for Whydah-Admin-SDK, used by all Whydah services and client applications.

## Known Hazards
Read before writing any code that touches sessions:
- **`DEFCONHandler` can call `System.exit(1)` on the embedding JVM.** It fires automatically from normal SDK calls via `WhydahApplicationSession.updateDefcon()`/`setDefcon()` — not an edge case you have to opt into.
- **`ApplicationMode` other than `PROD` disables TLS certificate validation and mutates the shared JVM cacerts keystore.** Non-PROD modes install a JVM-wide all-trusting `TrustManager`/`HostnameVerifier` and write bundled CA certs directly into the running JVM's on-disk `cacerts` file — this affects every other component sharing that JVM, not just this SDK's own connections.
- **`WhydahApplicationSession.getInstance()` is a JVM-wide singleton.** The first call's credentials win; later calls made with different credentials are silently ignored rather than erroring.

## Version Caution
`pom.xml`'s version, its `<scm><tag>`, and `knowledge.yaml`'s `version` field are known to disagree as of 2026-12. Never state "the current version is X" from a single file — check git tags / GitHub releases before citing a version. See the `whydah-sdk-release-and-version-drift` skill for how to resolve it.

## Related Skills
- `whydah-sdk-development` — primary entry point for working in this SDK
- `cantara-whydah` — Whydah ecosystem architecture

See `.claude/skills/` for 11 finer-grained, topic-specific skills (DEFCON, SSL/ApplicationMode, crypto payloads, Constretto config, backoff/retry, SMS-PIN flow, parallel API versions, internal UIB commands, version drift, local-simulator testing, knowledge.yaml signing) — this file stays a quick-orientation doc; the skills carry the depth.
