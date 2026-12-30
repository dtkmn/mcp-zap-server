"""Run the packaged release check against private Git and Docker fixtures only."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
CHECKER = ROOT / "plugins/mcp-zap-connect/scripts/check-scanner-release.sh"
SECRET = "fixture-private-secret"
FAKE_CURL = '''#!PYTHON
import os, sys
from pathlib import Path
args = sys.argv[1:]
with Path(os.environ["CHECK_FIXTURE_LOOKUPS"]).open("a") as output:
    print(args[-1], file=output)
assert args[0] == "--disable"
assert args[-1] == "https://api.github.com/repos/dtkmn/mcp-zap-server/commits/refs%2Ftags%2F" + os.environ["CHECK_FIXTURE_TAG"]
assert args[args.index("--header") + 1] == "Accept: application/vnd.github.sha"
assert args[args.index("--proto") + 1] == "=https"
assert "--max-time" in args and "--fail" in args and "--location" not in args
if os.environ.get("CHECK_FIXTURE_OFFLINE"):
    print("fixture-private-secret", file=sys.stderr)
    sys.exit(22)
print(os.environ["CHECK_FIXTURE_COMMIT"])
'''
FAKE_DOCKER = '''#!PYTHON
import json, os, sys
from pathlib import Path
args = sys.argv[1:]
root = Path(os.environ["CHECK_FIXTURE_ROOT"])
with Path(os.environ["CHECK_FIXTURE_CALLS"]).open("a") as output:
    output.write(json.dumps(args) + "\\n")
if args == ["context", "inspect", "--format", "{{.Endpoints.docker.Host}}"]:
    print(os.environ.get("CHECK_FIXTURE_ENDPOINT", "unix:///fixture/docker.sock"))
    sys.exit(0)
if args[:2] == ["ps", "-a"]:
    assert args == ["ps", "-a", "--no-trunc", "--filter", "label=com.docker.compose.project.working_dir=" + str(root),
                    "--filter", "label=com.docker.compose.service=mcp-server", "--format", "{{.ID}}"]
    if os.environ.get("CHECK_FIXTURE_INVENTORY_FAIL"):
        sys.exit(1)
    print(os.environ.get("CHECK_FIXTURE_IDS", ""))
    sys.exit(0)
if args[:2] == ["inspect", "--type"]:
    assert args == ["inspect", "--type", "container", "--format", "{{.Config.Image}}", "a" * 64]
    print(os.environ["CHECK_FIXTURE_RUNNING_IMAGE"])
    sys.exit(0)
assert args[:3] == ["compose", "--project-directory", str(root)]
assert args[3] == "--env-file" and args[5:7] == ["-f", str(root / "docker-compose.yml")]
if args[7:] == ["ps", "--all", "--quiet", "mcp-server"]:
    print(os.environ.get("CHECK_FIXTURE_PROJECT_IDS", os.environ.get("CHECK_FIXTURE_IDS", "")))
    sys.exit(0)
assert args[7:9] == ["config", "--images"] and args[9:] in (["mcp-server"], ["zap"], ["bootstrap"], ["postgres"])
if os.environ.get("CHECK_FIXTURE_COMPOSE"):
    print(json.loads(os.environ["CHECK_FIXTURE_COMPOSE"])[args[-1]])
    sys.exit(0)
if os.environ.get("CHECK_FIXTURE_FAIL"):
    print("fixture-private-secret", file=sys.stderr)
    raise SystemExit(1)
settings = dict(line.split("=", 1) for line in Path(args[4]).read_text().splitlines() if "=" in line)
tag = os.environ.get("IMAGE_TAG", settings.get("IMAGE_TAG", "v0.20.0")) or "v0.20.0"
zap = settings.get("ZAP_IMAGE", "zaproxy/zap-stable:2.17.0")
repo = settings.get("MCP_IMAGE_REPOSITORY", "dtkmn/mcp-zap-server")
# Compose returns a row per service. The two scanner services use the same image.
pg = "postgres:16-alpine@sha256:" + "a" * 64
mcp = repo + ":" + tag
bootstrap = os.environ.get("CHECK_FIXTURE_BOOTSTRAP", mcp)
images = {
    "postgres": [pg],
    "bootstrap": [pg, bootstrap],
    "zap": [bootstrap, zap, pg],
    "mcp-server": [pg, mcp, zap, bootstrap],
}
if args[-1] == "mcp-server" and "CHECK_FIXTURE_IMAGE" in os.environ:
    print(os.environ["CHECK_FIXTURE_IMAGE"])
else:
    print("\\n".join(images[args[-1]]))
'''


class PluginSetupReleaseTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="plugin-release-fixture-")
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name).resolve()
        self.checkout = self.directory / "scanner"
        self.checkout.mkdir()
        self.caller = self.directory / "unrelated-cwd"
        self.caller.mkdir()
        self.clients = self.directory / "private-clients"
        self.clients.mkdir(mode=0o700)
        (self.clients / "settings.json").write_text('{"key":"${CHECK_FIXTURE_VALUE}"}\n')
        self.cache = self.directory / "cache"
        self.cache.mkdir(mode=0o700)
        self.pin = self.cache / "mcp-zap-connect" / "v0.20.0.commit"
        self.lookups = self.directory / "github-lookups"
        self.environment = {
            "PATH": "/usr/bin:/bin", "LC_ALL": "C", "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_AUTHOR_NAME": "Fixture",
            "GIT_AUTHOR_EMAIL": "fixture@example.invalid", "GIT_COMMITTER_NAME": "Fixture",
            "GIT_COMMITTER_EMAIL": "fixture@example.invalid",
            "HOME": str(self.directory), "XDG_CACHE_HOME": str(self.cache),
        }
        self.git("init", "-q", "--object-format=sha1")
        contents = {
            ".env.example": (ROOT / ".env.example").read_text(),
            "docker-compose.yml": (ROOT / "docker-compose.yml").read_text(),
            "build.gradle": "version = '0.20.0'\n",
            ".mcp/server.json": '{"version":"0.20.0"}\n',
            "docs/getting-started/SELF_SERVE_FIRST_RUN.md": "# Released setup\n",
            "README.md": "Unrelated documentation\n",
        }
        for name in ("bootstrap-local.sh", "self-serve-doctor.sh", "scanner-readiness.sh"):
            contents["bin/" + name] = "#!/bin/bash\nexit 99\n"
        for name, content in contents.items():
            path = self.checkout / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
            if name.startswith("bin/"):
                path.chmod(0o700)
        self.git("add", ".")
        self.git("commit", "-qm", "Fixture release")
        self.commit = self.git("rev-parse", "HEAD").stdout.strip()
        self.git("tag", "v0.20.0")
        self.checker = CHECKER
        fake_bin = self.directory / "fake-bin"
        fake_bin.mkdir()
        for name, program in (("docker", FAKE_DOCKER), ("curl", FAKE_CURL)):
            executable = fake_bin / name
            executable.write_text(program.replace("#!PYTHON", "#!" + sys.executable, 1))
            executable.chmod(0o700)
        self.calls = self.directory / "docker-calls.jsonl"
        self.environment.update({
            "PATH": str(fake_bin) + ":/usr/bin:/bin",
            "CHECK_FIXTURE_VALUE": SECRET,
            "CHECK_FIXTURE_COMMIT": self.commit,
            "CHECK_FIXTURE_TAG": "v0.20.0", "CHECK_FIXTURE_LOOKUPS": str(self.lookups),
            "CHECK_FIXTURE_ROOT": str(self.checkout), "CHECK_FIXTURE_CALLS": str(self.calls),
        })

    def git(self, *arguments):
        return subprocess.run(["git", "-C", str(self.checkout), *arguments], env=self.environment,
                              capture_output=True, text=True, check=True, timeout=10)

    def existing_settings(self, setting):
        # Keep the disclosure canary in the fixture environment, never in a saved checkout.
        path = self.checkout / ".env"
        path.write_text(setting + "\nMCP_API_KEY=${CHECK_FIXTURE_VALUE}\n")
        path.chmod(0o600)
        return path

    def snapshot(self):
        result = {}
        for root in (self.checkout, self.clients):
            for path in root.rglob("*"):
                mode = path.lstat().st_mode
                if path.is_symlink():
                    value = str(path.readlink())
                elif path.is_file():
                    value = hashlib.sha256(path.read_bytes()).hexdigest()
                else:
                    value = "directory"
                result[str(path)] = (mode, value)
        return result

    def check(self, expected="COMPATIBLE", directory=None, docker=True, lookups=None):
        self.calls.unlink(missing_ok=True)
        self.lookups.unlink(missing_ok=True)
        before = self.snapshot()
        result = subprocess.run(
            ["/bin/bash", str(self.checker), "--directory", str(directory or self.checkout)],
            cwd=self.caller, env=self.environment, capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode, 0 if expected == "COMPATIBLE" else 2, result.stdout + result.stderr)
        self.assertTrue(result.stdout.startswith(expected + ":"), result.stdout + result.stderr)
        self.assertEqual(result.stderr, "")
        self.assertNotIn(SECRET, result.stdout + result.stderr)
        self.assertNotIn("${CHECK_FIXTURE_VALUE}", result.stdout + result.stderr)
        if lookups is not None:
            requested = self.lookups.read_text().splitlines() if self.lookups.exists() else []
            tag = self.environment["CHECK_FIXTURE_TAG"]
            url = "https://api.github.com/repos/dtkmn/mcp-zap-server/commits/refs%2Ftags%2F" + tag
            self.assertEqual(requested, [url] * lookups)
        self.assertEqual(self.snapshot(), before, "Compatibility checks must not modify installation/client state")
        self.assertEqual(self.calls.exists(), docker)
        if docker:
            calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
            self.assertEqual(sum(call[-3:] == ["config", "--images", "mcp-server"] for call in calls), 1)
            return calls[0]
        return None

    def warm_then_disconnect(self):
        call = self.check(lookups=1)
        self.environment["CHECK_FIXTURE_OFFLINE"] = "1"
        return call

    def test_fresh_checkout_uses_verified_template_then_works_offline(self):
        call = self.warm_then_disconnect()
        with self.subTest(stage="fresh checkout"):
            self.assertEqual(call[4], str(self.checkout / ".env.example"))
            self.assertFalse((self.checkout / ".env").exists())
        with self.subTest(stage="offline"):
            self.check(lookups=0)
            self.assertEqual(self.pin.read_bytes(), (self.commit + "\n").encode())
            self.assertEqual(self.pin.stat().st_mode & 0o777, 0o600)

    @unittest.skipUnless(shutil.which("docker"), "Docker Compose is required to render the release stack")
    def test_release_compose_resolves_both_scanner_services(self):
        # Render only the isolated files. Container inventory and the upstream tag lookup stay simulated.
        env = {key: os.environ[key] for key in ("PATH", "HOME") if key in os.environ}
        for setting, expected in (
            ("IMAGE_TAG=v0.19.0", "IMAGE_MISMATCH"),
            ("MCP_IMAGE_REPOSITORY=other.invalid/scanner", "IMAGE_MISMATCH"),
            ("", "COMPATIBLE"),
        ):
            with self.subTest(setting=setting):
                settings = self.checkout / ".env.example"
                if setting:
                    settings = self.checkout / ".env"
                    settings.write_text(setting + "\n")
                else:
                    (self.checkout / ".env").unlink(missing_ok=True)
                command = ["docker", "compose", "--project-directory", str(self.checkout),
                           "--env-file", str(settings), "-f", str(self.checkout / "docker-compose.yml"),
                           "config", "--images"]
                self.environment["CHECK_FIXTURE_COMPOSE"] = json.dumps({
                    service: subprocess.run(command + [service], env=env, cwd=self.checkout,
                                            capture_output=True, text=True, timeout=10, check=True).stdout.strip()
                    for service in ("postgres", "bootstrap", "zap", "mcp-server")
                })
                self.check(expected, lookups=1)
                self.assertEqual(self.pin.exists(), expected == "COMPATIBLE")

    def test_default_cache_is_created_for_a_fresh_user(self):
        del self.environment["XDG_CACHE_HOME"]
        self.warm_then_disconnect()
        self.check(lookups=0)
        pin = self.directory / ".cache" / "mcp-zap-connect" / "v0.20.0.commit"
        self.assertEqual(pin.read_text(), self.commit + "\n")

    def test_local_verification_failure_cannot_seed_offline_trust(self):
        self.environment["IMAGE_TAG"] = "latest"
        self.check("IMAGE_MISMATCH", lookups=1)
        self.assertFalse(self.pin.exists())
        del self.environment["IMAGE_TAG"]
        self.environment["CHECK_FIXTURE_OFFLINE"] = "1"
        self.check("RELEASE_UNAVAILABLE", docker=False, lookups=1)
        self.assertFalse(self.pin.exists())

    def test_next_release_requires_its_own_lookup(self):
        self.warm_then_disconnect()
        self.checker = self.directory / "next-release-checker.sh"
        self.checker.write_text(CHECKER.read_text().replace(
            "SCANNER_RELEASE_TAG='v0.20.0'", "SCANNER_RELEASE_TAG='v0.20.1'"))
        self.git("tag", "v0.20.1")
        self.environment["CHECK_FIXTURE_TAG"] = "v0.20.1"
        self.check("RELEASE_UNAVAILABLE", docker=False, lookups=1)

    def test_corrupt_or_linked_pin_is_rejected(self):
        self.warm_then_disconnect()
        self.pin.write_text(self.commit + "\nextra line\n")
        self.check("RELEASE_CACHE_INVALID", docker=False, lookups=0)
        self.pin.unlink()
        target = self.checkout / "untrusted-pin"
        target.write_text(self.commit + "\n")
        target.chmod(0o600)
        self.pin.symlink_to(target)
        self.check("RELEASE_CACHE_INVALID", docker=False, lookups=0)

    def test_checkout_cannot_supply_its_own_cache(self):
        self.environment["XDG_CACHE_HOME"] = str(self.checkout)
        self.check("RELEASE_CACHE_INVALID", docker=False, lookups=0)

    def test_checkout_case_alias_cannot_supply_its_own_cache(self):
        alias = self.checkout.with_name(self.checkout.name.upper())
        if not alias.exists() or not alias.samefile(self.checkout):
            self.skipTest("Fixture filesystem distinguishes case in directory names")
        self.environment["XDG_CACHE_HOME"] = str(alias / "bin" / "cache")
        self.check("RELEASE_CACHE_INVALID", docker=False, lookups=0)

    def test_root_cache_paths_are_rejected_before_creating_directories(self):
        # Intercept mkdir so even a regression cannot write outside this fixture under root.
        attempted = self.directory / "unexpected-mkdir"
        mkdir = self.directory / "fake-bin" / "mkdir"
        mkdir.write_text(f"#!{sys.executable}\nfrom pathlib import Path\n"
                         f"Path({str(attempted)!r}).touch()\nraise SystemExit(1)\n")
        mkdir.chmod(0o700)
        for base in ("/", f"/{self.directory.name}/missing"):
            with self.subTest(base=base):
                self.environment["XDG_CACHE_HOME"] = base
                self.check("RELEASE_CACHE_INVALID", docker=False, lookups=0)
                self.assertFalse(attempted.exists())

    def test_existing_settings_reports_clients_and_unrelated_edits_are_preserved(self):
        self.existing_settings("IMAGE_TAG=v0.20.0")
        (self.checkout / "reports").mkdir()
        (self.checkout / "reports/existing.html").write_text("existing evidence")
        (self.checkout / "README.md").write_text("unrelated local edit")
        call = self.check()
        self.assertEqual(call[4], str(self.checkout / ".env"))

    def test_effective_image_uses_compose_environment_precedence(self):
        env_file = self.existing_settings("IMAGE_TAG=v0.16.0")
        self.check("IMAGE_MISMATCH")
        self.environment["IMAGE_TAG"] = "v0.20.0"
        self.check()
        env_file.write_text("IMAGE_TAG=v0.20.0\n")
        self.environment["IMAGE_TAG"] = "latest"
        self.check("IMAGE_MISMATCH")
        env_file.unlink()
        self.check("IMAGE_MISMATCH")

    def test_wrong_head_and_same_named_fake_tag_are_rejected(self):
        self.git("commit", "--allow-empty", "-qm", "Different source")
        self.check("RELEASE_MISMATCH", docker=False)
        self.git("tag", "-f", "v0.20.0")
        self.check("RELEASE_MISMATCH", docker=False)
        self.git("checkout", "--detach", self.commit)
        self.check("RELEASE_MISMATCH", docker=False)

    def test_cached_release_rejects_a_retagged_checkout_while_offline(self):
        self.warm_then_disconnect()
        self.git("commit", "--allow-empty", "-qm", "Different source")
        self.git("tag", "-f", "v0.20.0")
        self.check("RELEASE_MISMATCH", docker=False, lookups=0)

    def test_older_installation_is_preserved(self):
        self.git("tag", "-d", "v0.20.0")
        self.git("tag", "v0.19.0")
        self.existing_settings("IMAGE_TAG=v0.19.0")
        self.check("RELEASE_MISMATCH", docker=False)

    def test_unavailable_or_invalid_upstream_reference_blocks_setup(self):
        self.environment["CHECK_FIXTURE_OFFLINE"] = "1"
        self.check("RELEASE_UNAVAILABLE", docker=False)
        del self.environment["CHECK_FIXTURE_OFFLINE"]
        for value in ("", SECRET, self.commit + "\n" + self.commit):
            with self.subTest(value=value):
                self.environment["CHECK_FIXTURE_COMMIT"] = value
                self.check("RELEASE_UNAVAILABLE", docker=False)

    def test_existing_container_accepts_only_the_release_or_its_temporary_ghcr_fallback(self):
        image = "dtkmn/mcp-zap-server:v0.20.0"
        self.existing_settings("IMAGE_TAG=v0.20.0")
        self.environment.update(CHECK_FIXTURE_IDS="a" * 64, CHECK_FIXTURE_RUNNING_IMAGE=image)
        self.warm_then_disconnect()
        self.environment["CHECK_FIXTURE_RUNNING_IMAGE"] = "ghcr.io/" + image
        self.check(lookups=0)
        for invalid in ("dtkmn/mcp-zap-server:v0.17.1", "dtkmn/mcp-zap-server:v0.19.0",
                        "ghcr.io/dtkmn/mcp-zap-server:latest",
                        "ghcr.io/ghcr.io/" + image, "other.invalid/" + image):
            with self.subTest(installed_image=invalid):
                self.environment["CHECK_FIXTURE_RUNNING_IMAGE"] = invalid
                self.check("IMAGE_MISMATCH", lookups=0)

    def test_explicit_ghcr_selection_requires_the_matching_repository_tag_and_container(self):
        repo = "ghcr.io/dtkmn/mcp-zap-server"
        (self.checkout / ".env").write_text(f"MCP_IMAGE_REPOSITORY={repo}\nZAP_IMAGE=ghcr.io/zaproxy/zaproxy:2.17.1\n")
        self.environment.update(CHECK_FIXTURE_IDS="a" * 64, CHECK_FIXTURE_RUNNING_IMAGE=repo + ":v0.20.0")
        self.warm_then_disconnect()
        self.environment["CHECK_FIXTURE_RUNNING_IMAGE"] = "dtkmn/mcp-zap-server:v0.20.0"
        self.check("IMAGE_MISMATCH", lookups=0)
        for invalid in ("ghcr.io/other/mcp-zap-server:v0.20.0", "ghcr.io/dtkmn/mcp-zap-server:latest"):
            self.environment.update(CHECK_FIXTURE_RUNNING_IMAGE=invalid, CHECK_FIXTURE_IMAGE=invalid)
            self.check("IMAGE_MISMATCH", lookups=0)

    def test_zap_dependency_cannot_mask_an_unrelated_scanner_repository(self):
        (self.checkout / ".env").write_text("MCP_IMAGE_REPOSITORY=other/image\nZAP_IMAGE=ghcr.io/dtkmn/mcp-zap-server:v0.20.0\n")
        self.check("IMAGE_MISMATCH")

    def test_mismatched_bootstrap_or_replaced_server_cannot_seed_the_pin(self):
        owner = "dtkmn/mcp-zap-server:v0.20.0"
        for bootstrap, server in (("dtkmn/mcp-zap-server:v0.19.0", owner),
                                  ("other.invalid/scanner:v0.20.0", owner),
                                  (owner, "other.invalid/scanner:v0.20.0"),
                                  (owner, "ghcr.io/" + owner)):
            with self.subTest(bootstrap=bootstrap, server=server):
                self.environment["CHECK_FIXTURE_BOOTSTRAP"] = bootstrap
                self.environment["CHECK_FIXTURE_IMAGE"] = "\n".join((
                    "postgres:16-alpine@sha256:" + "a" * 64, "zaproxy/zap-stable:2.17.0", server, bootstrap))
                self.check("IMAGE_MISMATCH", lookups=1)
                self.assertFalse(self.pin.exists())

    def test_existing_project_and_selected_directory_must_identify_the_same_container(self):
        self.warm_then_disconnect()
        for directory_id, project_id in (("", "a" * 64), ("a" * 64, ""), ("a" * 64, "b" * 64)):
            with self.subTest(directory_id=directory_id, project_id=project_id):
                self.environment["CHECK_FIXTURE_IDS"] = directory_id
                self.environment["CHECK_FIXTURE_PROJECT_IDS"] = project_id
                self.check("OWNERSHIP_CONFLICT", lookups=0)

    def test_unavailable_ambiguous_or_remote_inventory_blocks_setup(self):
        self.environment["CHECK_FIXTURE_INVENTORY_FAIL"] = "1"
        self.check("CHECK_FAILED")
        del self.environment["CHECK_FIXTURE_INVENTORY_FAIL"]
        self.environment["CHECK_FIXTURE_IDS"] = "a" * 64 + "\n" + "b" * 64
        self.check("OWNERSHIP_CONFLICT")
        self.environment["DOCKER_HOST"] = "tcp://remote.invalid"
        self.check("REMOTE_DOCKER_UNSUPPORTED")
        self.assertNotIn('"ps"', self.calls.read_text())

    def test_modified_helper_cannot_hide_behind_assume_unchanged(self):
        self.warm_then_disconnect()
        self.git("update-index", "--assume-unchanged", "bin/bootstrap-local.sh")
        (self.checkout / "bin/bootstrap-local.sh").write_text("#!/bin/bash\necho unexpected\n")
        self.check("MODIFIED_SETUP", docker=False, lookups=0)

    def test_staged_metadata_change_is_rejected_even_with_original_worktree_bytes(self):
        metadata = self.checkout / "build.gradle"
        original = metadata.read_bytes()
        metadata.write_text("version = 'development'\n")
        self.git("add", "build.gradle")
        metadata.write_bytes(original)
        self.check("MODIFIED_SETUP", docker=False)

    def test_linked_and_non_executable_helpers_are_rejected(self):
        helper = self.checkout / "bin/self-serve-doctor.sh"
        helper.chmod(0o600)
        self.check("MODIFIED_SETUP", docker=False)
        helper.chmod(0o700)
        target = self.directory / "external-helper"
        target.write_bytes(helper.read_bytes())
        target.chmod(0o700)
        helper.unlink()
        helper.symlink_to(target)
        self.check("MODIFIED_SETUP", docker=False)

    def test_custom_compose_selection_is_rejected_before_docker(self):
        for key in ("COMPOSE_FILE", "COMPOSE_ENV_FILES", "COMPOSE_PROFILES"):
            with self.subTest(key=key):
                self.environment[key] = "custom"
                self.check("CUSTOM_DEPLOYMENT", docker=False)
                del self.environment[key]
                env_file = self.existing_settings(key + "=custom")
                self.check("CUSTOM_DEPLOYMENT", docker=False)
                env_file.unlink()
        override = self.checkout / "compose.override.yaml"
        override.write_text("services: {}\n")
        self.check("CUSTOM_DEPLOYMENT", docker=False)

    def test_linked_private_settings_are_preserved_and_rejected(self):
        target = self.clients / "private.env"
        target.write_text("MCP_API_KEY=${CHECK_FIXTURE_VALUE}\n")
        (self.checkout / ".env").symlink_to(target)
        self.check("CUSTOM_DEPLOYMENT", docker=False)

    def test_wrong_directory_and_git_environment_do_not_select_another_checkout(self):
        for directory, code in (("relative", "INVALID_DIRECTORY"), ("/", "INVALID_DIRECTORY"),
                                (self.caller, "RELEASE_MISMATCH"),
                                (self.checkout / "bin", "RELEASE_MISMATCH")):
            with self.subTest(directory=directory):
                self.check(code, directory=directory, docker=False)
        for variable in ("GIT_DIR", "GIT_COMMON_DIR"):
            with self.subTest(variable=variable):
                self.environment[variable] = str(self.checkout / ".git")
                self.check("ENVIRONMENT_CONFLICT", docker=False, lookups=0)
                del self.environment[variable]

    def test_inherited_git_config_is_isolated_during_release_checks(self):
        self.environment["GIT_CONFIG_COUNT"] = "0"
        self.warm_then_disconnect()
        self.environment.update(GIT_CONFIG_COUNT="1", GIT_CONFIG_KEY_0="credential.interactive",
                                GIT_CONFIG_VALUE_0="false")
        self.check(lookups=0)

        # Either config channel alone would break an ordinary Git read of this checkout.
        self.environment.update(GIT_CONFIG_KEY_0="core.bare", GIT_CONFIG_VALUE_0=SECRET,
                                GIT_CONFIG_PARAMETERS=f"'core.bare={SECRET}'")
        with self.assertRaises(subprocess.CalledProcessError):
            self.git("rev-parse", "--show-toplevel")
        self.check(lookups=0)

    def test_compose_failure_and_ambiguous_output_do_not_disclose_private_values(self):
        self.environment["CHECK_FIXTURE_FAIL"] = "1"
        self.check("CONFIGURATION_INVALID")
        del self.environment["CHECK_FIXTURE_FAIL"]
        for image in ("", SECRET,
                      "dtkmn/mcp-zap-server:v0.20.0\ndtkmn/mcp-zap-server:v0.20.0",
                      "dtkmn/mcp-zap-server:v0.20.0\ndtkmn/mcp-zap-server:v0.16.0"):
            with self.subTest(image=image):
                self.environment["CHECK_FIXTURE_IMAGE"] = image
                self.check("IMAGE_MISMATCH")


if __name__ == "__main__":
    unittest.main()
