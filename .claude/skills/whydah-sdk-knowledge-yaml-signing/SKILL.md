---
name: whydah-sdk-knowledge-yaml-signing
description: Explains how this repo's knowledge.yaml (KCP manifest) gets ed25519-signed by the Cantara/.github reusable sign-kcp.yml workflow on push to main/master, what the serving.manifest/serving.mcp binding block means, and why knowledge.yaml.sig must never be hand-edited. Use before editing knowledge.yaml (adding/changing a unit, trigger list, or the serving block), before touching .github/workflows/sign-kcp.yml, or when a PR's diff doesn't include an updated .sig and someone is tempted to write one by hand.
---

# knowledge.yaml signing in Whydah-Java-SDK

This repo's KCP manifest is `knowledge.yaml` at the repo root, paired with a detached
signature file `knowledge.yaml.sig` (single base64 line, no trailing newline). Signing
is entirely CI-side — there is no local tooling for it: `pom.xml`, `README.md` and
`CLAUDE.md` contain no reference to KCP, signing, or `.sig` at all. Nothing in this repo
verifies the signature locally; it exists for external consumers that fetch the raw
manifest over HTTP.

## How signing actually fires

`.github/workflows/sign-kcp.yml` is a 12-line stub:

```yaml
on:
  push:
    branches: [main, master]
    paths: [knowledge.yaml]

jobs:
  sign:
    uses: Cantara/.github/.github/workflows/sign-kcp.yml@main
    secrets: inherit
```

All the real logic lives in the **org-level** `Cantara/.github` repo, not here — don't
go looking for a signing script in this repo. Two things follow from the trigger shape:

- **Path filter is `knowledge.yaml` only**, not `knowledge.yaml.sig`. The bot's own
  follow-up commit (below) touches only the `.sig` file, so it never matches this filter
  and never re-triggers itself — no manual loop-guard needed.
- It fires on push to `main` **or** `master` (this repo uses `master`). A PR branch
  doesn't trigger it; the signature only gets regenerated after merge.

After a merge that changes `knowledge.yaml`, the reusable workflow computes a fresh
ed25519 signature and pushes a follow-up commit, authored by `github-actions[bot]`,
that updates only `knowledge.yaml.sig`:

```
chore(kcp): update knowledge.yaml.sig [skip-sign]
```

Verified from history (`git log -- knowledge.yaml.sig`): every single `.sig` change in
this repo's history is one of these bot commits, always immediately following a human
commit that changed `knowledge.yaml`. There is no case of a human hand-editing the
`.sig` — don't be the first. If you compute or paste a signature by hand it will not
match what the reusable workflow derives, and the next push will just overwrite it
anyway, so hand-editing only wastes effort (or worse, ships a `.sig` that momentarily
doesn't match `knowledge.yaml` if something fails before CI gets to it).

## Practical implication for editing a unit or trigger

Adding/editing a `units:` entry, its `triggers:` list, `depends_on`, or anything else in
the manifest is plain YAML editing — no special tool. What changes is downstream:

1. Edit `knowledge.yaml` on a branch, open the PR as normal. **Expect the diff to NOT
   include a `.sig` change** — that's correct, not a missed step, since the workflow
   only runs on push to `main`/`master`.
2. Once merged, the sign workflow runs automatically and the bot pushes the updated
   `.sig` as a separate commit shortly after. If you need the signature to match
   *immediately* for some downstream check, you have to wait for that bot commit, not
   produce one yourself.
3. If the merge somehow doesn't produce a follow-up `.sig` commit (workflow failure,
   `Cantara/.github@main` changed incompatibly, etc.), that's a CI problem to fix at the
   org-level reusable workflow — this repo has nothing to fall back on.

## signing block fields (in `knowledge.yaml`)

```yaml
signing:
  scheme: ed25519
  scope: this-manifest
  public_key: "MCowBQYDK2VwAyEAuipgusnqU9vjf3p2yPVLD/DmERT6tBbLOqEETdxAhMU="
  signature: "https://raw.githubusercontent.com/Cantara/Whydah-Java-SDK/master/knowledge.yaml.sig"
```

`signature` is a URL, not an inline value — the actual bytes live in the sibling
`knowledge.yaml.sig` file and must be fetched separately. `scope: this-manifest` means
the signature covers this file alone (not some larger bundle), which is why *any* edit
to `knowledge.yaml` — including bumping `kcp_version` or `updated`, not just adding a
unit — invalidates the existing `.sig` and requires the same merge-then-wait flow above.

## serving block (KCP SPEC v0.26 §3.12)

Added in commit `4535f87f` alongside the jump to `kcp_version: "0.26"`:

```yaml
serving:
  manifest:
    - https://raw.githubusercontent.com/Cantara/Whydah-Java-SDK/master/knowledge.yaml
  mcp:
    - https://mcp.cantara.no/mcp
```

This tells a KCP consumer two separate things: where the *authoritative* copy of this
manifest lives (`serving.manifest`, so a stale cached copy can be distinguished from the
real one), and which MCP endpoint is the authorized representative that can actually
answer queries about this manifest's units (`serving.mcp`, the shared Cantara MCP
endpoint — this repo doesn't run its own). The in-file comment notes it's "Ignored by
pre-0.26 verifiers," so don't expect older KCP tooling anywhere in the org to react to
this block.

## A drift gotcha worth knowing about

`knowledge.yaml`'s own `version: 2.31.6-SNAPSHOT` field uses a completely different
numbering scheme than the Maven artifact (`pom.xml` is currently `3.1.15-SNAPSHOT`,
post `maven-release-plugin` on `3.1.14`). Nothing synchronizes them — the manifest
`version` field is maintained independently and the `maven-release-plugin` release
commits never touch `knowledge.yaml`. Don't treat the manifest's `version` as reflecting
the actual SDK release version, and don't assume bumping one bumps the other.
