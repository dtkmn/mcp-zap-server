# Publish a scanner release

Publish in this order:

**Reviewed commit → tag → draft release → Desktop attachment → downloaded-file
preflight → publish → verify images and Registry separately.**

**Do not click Publish release after creating the tag.** Save a draft first.
The **Release** workflow runs after publication and checks that the Desktop files
already exist. It does not package or attach them. A successful Desktop preview
build produces Actions artifacts; it does not attach public release downloads.

## Prerequisites

- The final release commit is on `main`, reviewed, and has passed its required
  checks. Use its approved full commit SHA throughout these steps.
- Scanner/application, all four plugin manifests, chart, Registry-source and
  server installation defaults match the intended scanner release version.
  The source version in `build.gradle` is the shared repository/plugin version;
  the release tag adds the leading `v`. From `0.18.0` onward, use the same
  version in the Desktop package, MCPB manifest, and lockfile.
  Fresh plugin setup selects that same tag and scanner image.
  Development source may advance before image, chart and Registry preparation;
  complete that preparation before creating the release tag.
  Run `mcp-publisher validate .mcp/server.json` without publishing. Check both
  OCI identifiers against the intended tag. Their installation guide must
  match that tag, including the external database and signing requirements.
- GitHub immutable releases are enabled. GitHub CLI is already authenticated
  with access to the repository and its draft releases; Python 3 is available.
- The release notes explain supported behavior, compatibility, upgrade steps and
  known limitations. Do not claim images, Registry entries or downloads are
  available before verifying each publication.

Run commands from a repository checkout containing the approved commit. Replace
the commit placeholder with the approved full SHA. The creation, workflow and
publication commands below change remote state; run each only when ready for
that step.

```bash
REPOSITORY=dtkmn/mcp-zap-server
RELEASE_TAG=REPLACE_WITH_INTENDED_RELEASE_TAG
RELEASE_COMMIT=REPLACE_WITH_APPROVED_FULL_COMMIT_SHA
```

## 1. Create the tag and save a draft

Choose the shared version once the release contents are agreed. Update the
scanner, client packages and installation pins together in the release commit.
Record the shared version and supported scanner release in the release notes.

Set the plugin's scanner checkout and image to the intended release before
tagging the reviewed commit. Test fresh setup and existing-installation
preservation locally. After publication, verify that fresh Codex and Claude
Code setups can obtain the official tag and image.
Keep setup examples pinned to the intended version. Link to the
[latest release](https://github.com/dtkmn/mcp-zap-server/releases/latest)
for downloads and reserve `main` for development.

Use a checkout of the approved commit with `origin` pointing to the intended
repository. The command below fetches the release tags and verifies that
`HEAD` is the approved SHA. The version check reads the files committed at that
SHA, checks the intended tag against the shared version, and requires a fresh
tag with a version above the highest stable release tag. After publication,
the Release workflow checks the tagged source and package contents again
before publishing images.

```bash
[[ "$RELEASE_COMMIT" =~ ^[0-9a-f]{40}$ ]] &&
test "$(git rev-parse HEAD)" = "$RELEASE_COMMIT" &&
git fetch origin --tags &&
python3 scripts/check-plugin-version.py --prepare-tag "$RELEASE_TAG" &&
git tag "$RELEASE_TAG" "$RELEASE_COMMIT" &&
git push origin "refs/tags/$RELEASE_TAG"
```

Create the release as a **draft**, using that existing tag:

```bash
gh release create "$RELEASE_TAG" --repo "$REPOSITORY" --verify-tag --draft \
  --title "$RELEASE_TAG" \
  --notes-file "docs/releases/RELEASE_NOTES_${RELEASE_TAG#v}.md"
```

In the GitHub web interface, the equivalent is **Save draft**, not **Publish
release**. Use the prerelease setting for a scanner prerelease; a stable scanner release may include a preview Desktop connector.

## 2. Attach the tagged Desktop package

Dispatch **Claude Desktop MCPB** from **main**, providing the existing draft's
scanner tag in `draft_release_tag`:

```bash
gh workflow run claude-desktop-mcpb.yml --repo "$REPOSITORY" --ref main \
  --raw-field "draft_release_tag=$RELEASE_TAG"
```

Open that run in GitHub Actions. Wait for **both** the build and **Attach Desktop
assets to existing scanner draft** jobs to succeed. Check the run summary shows
the selected tag and approved commit. The workflow runs trusted workflow code
from `main` and packages the tagged source; the tag's scanner version must match
`build.gradle` and its source must be reachable from `main`.

The draft must contain all four files, using the Desktop version from the tagged
package metadata. For scanner release `v0.20.0`, the expected filenames are

```text
mcp-zap-connect-claude-desktop-0.20.0.mcpb
mcp-zap-connect-claude-desktop-0.20.0.mcpb.sha256
mcp-zap-connect-claude-desktop-0.20.0-setup.md
mcp-zap-connect-claude-desktop-0.20.0-setup.md.sha256
```

**Stop if any file is missing, empty or incomplete.** A preview artifact in
Actions is not an attached release asset. The attachment workflow requires an
existing mutable draft and refuses to overwrite assets. If a failed run left
partial files, inspect that draft and deliberately resolve the conflicting files
before retrying. It does no automatic cleanup or replacement.

## 3. Review downloads and run the preflight

Review the attached setup guide for the selected scanner version and inspect the
packaging run's source and outputs. Immediately before publication, run:

```bash
python3 scripts/verify-release-draft.py --repo "$REPOSITORY" \
  --tag "$RELEASE_TAG" --commit "$RELEASE_COMMIT"
```

The helper makes only GitHub GET requests. It verifies the tag, approved commit,
ancestry from `main`, tagged scanner and Desktop versions, mutable draft state,
and all four complete asset records. It downloads all four files into a private
temporary directory, checks their sizes, available GitHub digests and both exact
filename checksums, then removes the downloads. It rechecks source, draft state
and asset metadata to detect changes during verification.

**Any `STOP` or nonzero result blocks publication.** Inspect and fix the draft
while it is still mutable, then rerun the check. A `PASS` is a point-in-time
asset check, not a source review, a reproducible-build attestation, or proof that
images and the Registry are published. It cannot prevent someone from bypassing
this procedure through GitHub's Publish button.

## 4. Publish only through the successful preflight

After reviewing the guide and packaging run, use this guarded command so a
failed preflight cannot continue to publication:

```bash
python3 scripts/verify-release-draft.py --repo "$REPOSITORY" \
  --tag "$RELEASE_TAG" --commit "$RELEASE_COMMIT" &&
gh release edit "$RELEASE_TAG" --repo "$REPOSITORY" --draft=false
```

Publication makes the assets immutable and triggers **Release**. Verify that run
finishes its tests, SBOM generation and AMD64/ARM64 image publication to both
GHCR and Docker Hub. Check actual versioned image manifests and public downloaded
checksums before announcing installation availability. MCP Registry publication
is a separate operation; verify its version and image references independently.

## If an incomplete release is already published

Published immutable releases cannot receive missing assets. Rerunning **Release**
or the draft attachment workflow cannot repair that condition. Preserve the tag
and prepare a new scanner version, then follow the draft-first sequence above.
Do not weaken the asset guard or disable immutability to work around it. Deleting
an immutable release does not make its tag name reusable. See
[GitHub's immutable release rules](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases).

See the [Desktop package guide](../../packaging/claude-desktop/README.md#prepare-downloads-for-a-normal-scanner-release)
for packaging details and the [release archive](README.md) for version-specific
upgrade guides.
