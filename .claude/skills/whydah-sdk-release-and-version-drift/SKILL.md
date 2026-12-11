---
name: whydah-sdk-release-and-version-drift
description: Explains why Whydah-Java-SDK has three disagreeing version numbers (pom.xml, pom.xml's scm/tag, knowledge.yaml) and how to find the real current release from git tags/GitHub instead. Use this whenever you are about to state "the current version of Whydah-Java-SDK is X", about to bump a dependent project's Whydah-Java-SDK version, or confused because two files in this repo give different version numbers.
---

# Whydah-Java-SDK release and version drift

This repo has **three** places that claim to know the current version, and as of
2026-12-11 they actively disagree. None of them alone is trustworthy.

| Source | Value | What it actually is |
|---|---|---|
| `pom.xml` `<version>` | `3.1.15-SNAPSHOT` | The live Maven dev version — this one tracks reality |
| `pom.xml` `<scm><tag>` | `Whydah-Java-SDK-2.31.7` | Stale. Left over from a much older release line |
| `knowledge.yaml` `version:` | `2.31.6-SNAPSHOT` | Stale. Hand-maintained, not touched since 2026-03-10 |

**The real latest released version is found from git tags / GitHub releases, not
from any file in the tree.** At the time this was verified:

```
git tag --sort=-creatordate | head -5
Whydah-Java-SDK-3.1.14   # latest release
Whydah-Java-SDK-3.1.13
Whydah-Java-SDK-3.1.12
...
```

`pom.xml`'s `<version>3.1.15-SNAPSHOT</version>` is consistent with this (next dev
iteration after releasing 3.1.14) — the plain Maven version field is the one field
that's actually kept in sync by the release process, because `maven-release-plugin`
rewrites it directly on every release.

## Why `<scm><tag>` is wrong and will stay wrong

`git blame` on `pom.xml` line 18 shows the `<tag>Whydah-Java-SDK-2.31.7</tag>` line
was last written by commit `a1a10e48` — authored by `Jenkins`, message
`[maven-release-plugin] prepare for next development iteration`. That's the exact
commit that is currently `HEAD`. So the *same* release-plugin step that correctly
bumped `<version>` to `3.1.15-SNAPSHOT` wrote a completely unrelated old tag
(`2.31.7`, created 2025-10-31 — a full major-version era before the `3.0.0` jump)
into the `<scm><tag>` field, instead of either the tag it just cut (`3.1.14`,
created 2026-09-18) or a cleared/placeholder value.

Practical upshot: **never read `<scm><tag>` as "the current release."** It is a
release-plugin artifact that silently went stale across the 2.x → 3.x transition
and nothing re-syncs it. Don't "fix" it reflexively either — check with whoever
owns the release flow before touching it, since some release tooling expects it to
hold a specific placeholder and changing it blind can break the next release-plugin
run.

## Why `knowledge.yaml`'s `version:` is wrong

`git blame knowledge.yaml` shows the `version: 2.31.6-SNAPSHOT` line was last
touched 2026-03-10 (`a297ce35b`). Fifteen-plus releases have shipped since
(`3.0.0` through `3.1.14`), and this field was never updated — it's a hand-written
KCP manifest field, not generated from `pom.xml` or git tags, so it drifts forever
unless someone edits it on purpose. Note the surrounding manifest fields *were*
touched more recently (`updated: "2026-06-20"` by commit `7572968da`, `kcp_version`
bumped to `0.26` by `4535f87f4` on 2026-07-14) — so "the file was edited recently"
does **not** imply the `version:` field inside it is current. Check that one field
specifically.

## How to actually answer "what version is this SDK on"

1. **Released version**: `git tag --sort=-creatordate | head -1` (pattern
   `Whydah-Java-SDK-<semver>`), or the GitHub Releases page for
   `Cantara/Whydah-Java-SDK`. Tags are annotated by `maven-release-plugin` as part
   of its normal `prepare release` step, so they are reliable.
2. **In-development version**: `pom.xml`'s top-level `<version>` — this is a real
   `-SNAPSHOT` and is kept honest by the same release-plugin flow.
3. Do **not** use `<scm><tag>` or `knowledge.yaml`'s `version:` as evidence of
   either of the above — treat both as unreliable until someone actively
   reconciles them.
4. If you need to point a dependent project (e.g. Whydah-Admin-SDK or an
   application POM) at "the latest Whydah-Java-SDK", resolve it against
   Cantara's Nexus, not by reading this repo's files:
   - Releases: `https://mvnrepo.cantara.no/content/repositories/releases/`
   - Snapshots: `https://mvnrepo.cantara.no/content/repositories/snapshots/`
   (both declared in `pom.xml`'s `<repositories>` block).

## CI split: legacy Travis vs. current GitHub Actions

Don't assume `.travis.yml` is live CI just because it's present in the tree.

- `.travis.yml` was last touched 2019-05-01 ("added travis config") and runs on
  `dist: trusty` with Azul **Zulu 8** (`zulu-8` from the Azul apt repo) —
  `mvn clean test -Dcheckstyle.skip=true`. The repo is now Java 21
  (`pom.xml` `<java.version>21</java.version>`), so this config predates the
  current JDK target by years and is not representative of what actually runs on
  commits today. Nothing recent in git history touches it.
- The actual CI signal is split across two systems:
  - **Jenkins** (`jenkins.cantara.no/buildStatus/icon?job=Whydah-Java-SDK`, badge
    in `README.md`) is what runs the Maven build/release — it's the `Jenkins`
    author behind every `[maven-release-plugin] prepare release ...` commit, i.e.
    it owns the actual version bumps and tags.
  - **GitHub Actions** (`.github/workflows/`) only has two jobs, neither of which
    builds/tests the library:
    - `codeql-analysis.yml` — CodeQL security scanning, on push/PR to `master`
      plus a weekly `cron: '25 4 * * 0'` run, Java 21, `actions/checkout@v3` +
      `github/codeql-action@v2`.
    - `sign-kcp.yml` — a 7-line reusable-workflow call
      (`uses: Cantara/.github/.github/workflows/sign-kcp.yml@main`) that signs
      `knowledge.yaml` whenever it changes on `main`/`master`. This is what
      produces/updates `knowledge.yaml.sig`. If you edit `knowledge.yaml` by hand
      (e.g. finally fixing the stale `version:` field above), expect this
      workflow to re-sign it on merge — don't hand-edit `knowledge.yaml.sig`.

So: "is CI green" for this repo really means checking the Jenkins job, not a
GitHub Actions badge — GH Actions here is security scanning + manifest signing
only.
