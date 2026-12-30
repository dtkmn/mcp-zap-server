#!/usr/bin/env python3
"""Check shared scanner and client versions for development or release."""

import argparse
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
from typing import NamedTuple


PLUGIN_NAME = "mcp-zap-connect"
PLUGIN_ROOT = f"plugins/{PLUGIN_NAME}"
DESKTOP_ROOT = "packaging/claude-desktop"
MANIFESTS = ("plugin.json", ".claude-plugin/plugin.json", ".cursor-plugin/plugin.json")
ADDITIONAL_MANIFESTS = (".antigravity-plugin/plugin.json",)


class VersionCheckError(Exception):
    """A missing or inconsistent version contract."""


def main():
    args = parse_args()
    repo = args.repo.resolve()
    try:
        if args.alignment_only:
            message = check_working_tree_alignment(repo)
        elif args.prepare_tag is not None:
            message = check_tag_candidate(repo, args.prepare_tag)
        else:
            message = check_release_against_baseline(repo, args.base_ref)
    except (VersionCheckError, OSError) as error:
        print(f"Plugin version check failed: {error}", file=sys.stderr)
        return 1
    print(message)
    return 0


def check_working_tree_alignment(repo):
    files = working_payload(repo)
    version = check_alignment(files, (repo / "build.gradle").read_text())
    return (
        f"Shared version {version} agrees across the project, client manifests, "
        "Desktop package and scanner pins."
    )


def check_tag_candidate(repo, tag):
    commit = resolve_commit(repo, "HEAD")
    gradle_source = git(repo, "show", f"{commit}:build.gradle").decode()
    version = check_alignment(committed_payload(repo, commit), gradle_source)

    if tag != f"v{version}":
        raise VersionCheckError(f"Intended tag {tag} must match the committed version v{version} at {commit}.")
    if "+" in version:
        raise VersionCheckError(f"Release image tags cannot contain SemVer build metadata: {tag}.")
    if tag_exists(repo, tag):
        raise VersionCheckError(f"Local tag {tag} already exists. Choose a new release version.")
    baseline = latest_stable_tag(repo, exclude_head=False)
    if not version_is_greater(version, baseline[1:]):
        raise VersionCheckError(f"Intended tag {tag} does not advance the latest stable tag {baseline}.")
    return f"Committed versions and local release history allow {tag} at {commit}."


def check_release_against_baseline(repo, base_ref):
    baseline = base_ref or latest_stable_tag(repo, exclude_head=True)
    baseline_commit = resolve_commit(repo, baseline)
    previous = committed_payload(repo, baseline_commit)
    previous_plugin = read_plugin_version(previous, "baseline")
    previous_project = read_project_version(
        git(repo, "show", f"{baseline_commit}:build.gradle").decode(), "baseline"
    )
    current = working_payload(repo)
    current_version = check_alignment(current, (repo / "build.gradle").read_text())
    changed = previous != current
    if changed:
        # Older releases could have separate plugin and project versions.
        if not version_is_greater(current_version, previous_plugin):
            raise VersionCheckError(
                f"Plugin payload changed since {baseline}, but version {current_version} "
                f"does not advance {previous_plugin}. Bump the shared project and client versions."
            )
        if not version_is_greater(current_version, previous_project):
            raise VersionCheckError(
                f"Plugin payload changed since {baseline}, but shared version {current_version} "
                f"does not advance repository version {previous_project}. Choose a new release version."
            )

    release_tag = f"v{current_version}"
    if tag_exists(repo, release_tag):
        tagged_commit = resolve_commit(repo, f"refs/tags/{release_tag}")
        if current != committed_payload(repo, tagged_commit):
            raise VersionCheckError(
                f"Plugin payload differs from existing local tag {release_tag}. "
                "Choose a new project/plugin version; do not reuse the tag."
            )
    change = "advanced" if changed else "unchanged"
    return (
        f"Plugin {PLUGIN_NAME} {current_version}: project and manifests agree "
        f"(including Claude Desktop); payload {change} against {baseline}."
    )


def check_alignment(files, gradle_source):
    plugin_version = read_plugin_version(files, "current")
    project_version = read_project_version(gradle_source, "current")
    if plugin_version != project_version:
        raise VersionCheckError(
            f"Plugin version {plugin_version} must match project version {project_version}."
        )
    check_desktop_version(files, project_version)
    check_scanner_pins(files, f"v{project_version}")
    return project_version


def check_scanner_pins(files, release_tag):
    def pins_in(plugin_path, pattern):
        file = files.get(f"{PLUGIN_ROOT}/{plugin_path}")
        if file is None:
            return []
        return re.findall(pattern, file.content, re.MULTILINE)

    expected = [release_tag.encode()]
    template = files.get(".env.example")
    if template is None or re.findall(rb"^IMAGE_TAG=(.*)$", template.content, re.MULTILINE) != expected:
        raise VersionCheckError(f"The bundled .env.example must select IMAGE_TAG={release_tag}.")
    guard = pins_in("scripts/check-scanner-release.sh", rb"^SCANNER_RELEASE_TAG='([^']+)'$")
    if guard != expected:
        raise VersionCheckError(f"The scanner compatibility check must select {release_tag}.")
    setup = pins_in("skills/setup-local-scanner/SKILL.md", rb"^ *git clone --branch (\S+)")
    if setup != expected:
        raise VersionCheckError(f"Fresh plugin setup must clone the matching scanner tag {release_tag}.")


def read_plugin_version(payload, label):
    versions = []
    manifests = MANIFESTS + tuple(
        name for name in ADDITIONAL_MANIFESTS
        if label != "baseline" or f"{PLUGIN_ROOT}/{name}" in payload
    )
    for name in manifests:
        path = f"{PLUGIN_ROOT}/{name}"
        if path not in payload:
            raise VersionCheckError(f"Missing {label} plugin manifest: {name}")
        try:
            manifest = json.loads(payload[path].content)
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise VersionCheckError(f"Invalid {label} plugin manifest: {name}") from error
        if not isinstance(manifest, dict) or manifest.get("name") != PLUGIN_NAME:
            raise VersionCheckError(f"Unexpected plugin name in {label} manifest: {name}")
        version = manifest.get("version")
        parse_version(version)
        versions.append(version)
    if len(set(versions)) != 1:
        raise VersionCheckError(f"The {len(manifests)} {label} plugin manifest versions must match.")
    return versions[0]


def read_project_version(source, label):
    versions = re.findall(r"^version = '([^'\r\n]+)'$", source, re.MULTILINE)
    assignments = re.findall(r"^\s*version\s*=", source, re.MULTILINE)
    if len(versions) != 1 or len(assignments) != 1:
        raise VersionCheckError(f"The {label} build.gradle must declare exactly one literal project version.")
    parse_version(versions[0], "Project version")
    return versions[0]


def check_desktop_version(payload, expected):
    for name in ("manifest.json", "package.json", "package-lock.json"):
        path = f"{DESKTOP_ROOT}/{name}"
        try:
            data = json.loads(payload[path].content)
            versions = [data["version"]]
            if name == "package-lock.json":
                versions.append(data["packages"][""]["version"])
        except (KeyError, TypeError, ValueError) as error:
            raise VersionCheckError(f"Missing or invalid Desktop version metadata in {path}.") from error
        if any(version != expected for version in versions):
            raise VersionCheckError(f"Desktop version in {path} must match project version {expected}.")


# Inputs shipped by the Desktop build, plus the recipe that selects and packages them.
DESKTOP_INPUTS = ("server", "manifest.json", ".mcpbignore", "package.json", "package-lock.json",
                  "README.md", "SETUP.md", "scripts/build.mjs")
PAYLOAD_PATHS = (PLUGIN_ROOT, *(f"{DESKTOP_ROOT}/{name}" for name in DESKTOP_INPUTS),
                 "LICENSE", "docker-compose.yml", ".env.example", "bin/bootstrap-local.sh", "bin/self-serve-doctor.sh")
GENERATED_DIRECTORIES = {".git", "node_modules", "__pycache__"}


class PackageFile(NamedTuple):
    mode: str
    content: bytes


def working_payload(repo):
    payload = {}
    names = git(repo, "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", *PAYLOAD_PATHS)
    for raw_name in set(names.split(b"\0")) - {b""}:
        name = os.fsdecode(raw_name)
        if not is_payload_path(name):
            continue
        path = repo / name
        if any(parent.is_symlink() for parent in (path, *path.parents) if parent != repo):
            raise VersionCheckError(f"Linked plugin paths are not supported: {name}")
        if not path.exists():
            continue  # A tracked deletion is a payload change.
        if not path.is_file():
            raise VersionCheckError(f"Plugin payload must contain regular files: {name}")
        mode = "100755" if path.stat().st_mode & stat.S_IXUSR else "100644"
        payload[name] = PackageFile(mode, path.read_bytes())
    return payload


def committed_payload(repo, commit):
    payload = {}
    for entry in git(repo, "ls-tree", "-rz", commit, "--", *PAYLOAD_PATHS).split(b"\0"):
        if not entry:
            continue
        metadata, raw_name = entry.split(b"\t", 1)
        mode, kind, oid = metadata.decode().split()
        name = os.fsdecode(raw_name)
        if not is_payload_path(name):
            continue
        if kind != "blob" or mode not in ("100644", "100755"):
            raise VersionCheckError(f"Unsupported linked or special baseline plugin file: {name}")
        payload[name] = PackageFile(mode, git(repo, "cat-file", "blob", oid))
    return payload


def is_payload_path(name):
    return not GENERATED_DIRECTORIES.intersection(Path(name).parts)


def tag_exists(repo, tag):
    return tag in git(repo, "tag", "--list", tag).decode().splitlines()


def latest_stable_tag(repo, *, exclude_head):
    """Choose the highest local stable tag, optionally excluding tags at HEAD."""
    head = resolve_commit(repo, "HEAD") if exclude_head else None
    candidates = []
    for tag in git(repo, "tag", "--list", "v*").decode().splitlines():
        match = RELEASE_TAG.fullmatch(tag)
        if not match:
            continue
        if exclude_head and resolve_commit(repo, f"refs/tags/{tag}") == head:
            continue
        candidates.append((tuple(map(int, match.groups())), tag))
    if candidates:
        _, latest_tag = max(candidates)
        return latest_tag
    if exclude_head:
        raise VersionCheckError(
            "No other local vX.Y.Z tag is available; fetch release history "
            "or supply --base-ref explicitly. This check does not fetch tags."
        )
    raise VersionCheckError("No local vX.Y.Z tag is available; fetch release history before tagging.")


def resolve_commit(repo, ref):
    return git(repo, "rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}").decode().strip()


def git(repo, *args):
    result = subprocess.run(
        ["git", "-C", str(repo), *args], capture_output=True, check=False
    )
    if result.returncode:
        raise VersionCheckError(f"Git inspection failed ({args[0]}); check the repository and ref.")
    return result.stdout


# A numeric component can start with zero only if its value is exactly zero.
VERSION_NUMBER = r"(?:0|[1-9][0-9]*)"
VERSION_CORE = rf"({VERSION_NUMBER})\.({VERSION_NUMBER})\.({VERSION_NUMBER})"
PRERELEASE_ID = rf"(?:{VERSION_NUMBER}|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
SEMVER = re.compile(
    VERSION_CORE
    + rf"(?:-({PRERELEASE_ID}(?:\.{PRERELEASE_ID})*))?"
    + r"(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?"
)
RELEASE_TAG = re.compile("v" + VERSION_CORE)


def parse_version(version, label="Plugin version"):
    match = SEMVER.fullmatch(version) if isinstance(version, str) else None
    if match is None:
        raise VersionCheckError(f"{label} must be a valid SemVer string.")
    return tuple(map(int, match.group(1, 2, 3))), match.group(4)


def version_is_greater(current, previous):
    current_core, current_pre = parse_version(current)
    previous_core, previous_pre = parse_version(previous)
    if current_core != previous_core:
        return current_core > previous_core
    if current_pre == previous_pre:
        return False  # Build metadata does not change SemVer precedence.
    if current_pre is None or previous_pre is None:
        return current_pre is None
    current_parts, previous_parts = current_pre.split("."), previous_pre.split(".")
    for left, right in zip(current_parts, previous_parts):
        if left == right:
            continue
        if left.isdigit() and right.isdigit():
            return int(left) > int(right)
        if left.isdigit() != right.isdigit():
            return not left.isdigit()
        return left > right
    return len(current_parts) > len(previous_parts)


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[1])
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--alignment-only", action="store_true",
        help="Check working-tree versions and scanner pins without a release baseline.",
    )
    mode.add_argument(
        "--prepare-tag", metavar="TAG",
        help="Check committed HEAD against the intended new release tag and local release history.",
    )
    mode.add_argument(
        "--base-ref",
        help="Exact Git baseline; default: highest local stable vX.Y.Z tag not pointing at HEAD.",
    )
    return parser.parse_args()


if __name__ == "__main__":
    sys.exit(main())
