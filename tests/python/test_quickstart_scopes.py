import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
DOCKER = shutil.which("docker")
SIGNING_SECRET = "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET"
NATIVE_ALIASES = (
    "MCP_SERVER_AUTH_APIKEYS_0_CLIENTID",
    "MCP_SERVER_AUTH_APIKEYS_0_KEY",
    "MCP_SERVER_AUTH_APIKEYS_0_SCOPES",
)


class QuickStartScopesTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        (self.root / "bin").mkdir()
        shutil.copy2(ROOT / "bin/bootstrap-local.sh", self.root / "bin/bootstrap-local.sh")
        shutil.copy2(ROOT / ".env.example", self.root / ".env.example")
        shutil.copy2(ROOT / "docker-compose.yml", self.root / "docker-compose.yml")
        self.environment = {
            name: value
            for name, value in os.environ.items()
            if not name.startswith(("MCP_", "ZAP_", "JWT_", "LOCAL_ZAP_", "COMPOSE_"))
            and name not in ("BASH_ENV", "ENV", "CDPATH", "IMAGE_TAG")
        }

    def bootstrap(self, *arguments, expected_error=None):
        result = subprocess.run(
            ["bash", str(self.root / "bin/bootstrap-local.sh"), *arguments],
            cwd=self.root,
            env=self.environment,
            capture_output=True,
            text=True,
            timeout=15,
        )
        if expected_error:
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(expected_error, result.stderr)
        else:
            self.assertEqual(result.returncode, 0, result.stderr)
        return result

    def settings(self):
        return dict(
            line.split("=", 1)
            for line in (self.root / ".env").read_text().splitlines()
            if line and not line.startswith("#") and "=" in line
        )

    def test_fresh_bootstrap_creates_and_preserves_private_personal_client_settings(self):
        self.bootstrap()
        settings = self.settings()
        self.assertNotIn("MCP_CLIENT_SCOPES", settings)
        self.assertNotIn("MCP_CLIENT_CONFIG_FILE", settings)
        for name in NATIVE_ALIASES:
            self.assertNotIn(name, settings)
        keys = {settings["MCP_API_KEY"], settings["ZAP_API_KEY"], settings[SIGNING_SECRET]}
        self.assertEqual(len(keys), 3)
        for key in keys:
            self.assertRegex(key, r"^[a-f0-9]{64}$")
        self.assertEqual(settings["MCP_SECURITY_MODE"], "api-key")
        self.assertEqual(settings["MCP_SECURITY_ENABLED"], "true")
        self.assertEqual(settings["JWT_ENABLED"], "false")
        self.assertEqual((self.root / ".env").stat().st_mode & 0o777, 0o600)
        self.assertTrue((self.root / "zap-workplace/zap-wrk").is_dir())
        before = (self.root / ".env").read_bytes()
        self.bootstrap()
        self.assertEqual((self.root / ".env").read_bytes(), before)

    def test_existing_legacy_settings_and_keys_are_not_rewritten(self):
        existing = b"# operator settings\nMCP_API_KEY=existing-key\nMCP_CLIENT_ID=custom-client\n"
        path = self.root / ".env"
        path.write_bytes(existing)
        path.chmod(0o640)
        before = path.stat()
        result = self.bootstrap()
        self.assertEqual(path.read_bytes(), existing)
        self.assertEqual(path.stat().st_mtime_ns, before.st_mtime_ns)
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertIn("preserved", result.stdout)
        self.assertFalse((self.root / "zap-workplace").exists())

    def test_existing_explicit_scopes_and_native_multi_client_configuration_are_preserved(self):
        for scopes in ("zap:report:read", "*", ""):
            with self.subTest(scopes=scopes):
                existing = (
                    "MCP_API_KEY=existing-key\n"
                    f"MCP_SERVER_AUTH_APIKEYS_0_SCOPES={scopes}\n"
                    "MCP_SERVER_AUTH_APIKEYS_0_CLIENTID=reader\n"
                    "MCP_SERVER_AUTH_APIKEYS_0_KEY=reader-key\n"
                    "MCP_SERVER_AUTH_APIKEYS_1_CLIENTID=admin\n"
                    "MCP_SERVER_AUTH_APIKEYS_1_KEY=admin-key\n"
                    "MCP_SERVER_AUTH_APIKEYS_1_SCOPES=*\n"
                ).encode()
                (self.root / ".env").write_bytes(existing)
                self.bootstrap()
                self.assertEqual((self.root / ".env").read_bytes(), existing)

    def test_ghcr_requires_start_before_writing_settings(self):
        self.bootstrap("--ghcr", expected_error="--ghcr requires --start")
        self.assertFalse((self.root / ".env").exists())

    def render_images(self, *, ghcr=True, override=""):
        script = """
            source bin/bootstrap-local.sh
            USE_GHCR="$1"
            read_release_config
            if [[ -n "$2" ]]; then export "$2"; fi
            compose_release config --images
            compose config --images
        """
        return subprocess.run(
            ["bash", "-c", script, "test", str(int(ghcr)), override], cwd=self.root, env=self.environment,
            capture_output=True, text=True, timeout=15,
        )

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_ghcr_overrides_only_apply_to_one_compose_invocation(self):
        self.bootstrap()
        before = (self.root / ".env").read_bytes()
        settings = self.settings()
        mcp = f"dtkmn/mcp-zap-server:{settings['IMAGE_TAG']}"
        zap = settings["ZAP_IMAGE"]
        result = self.render_images()
        self.assertEqual(result.returncode, 0, result.stderr)
        images = result.stdout.splitlines()
        self.assertCountEqual(images[:2], ["ghcr.io/" + mcp, zap.replace("zaproxy/zap-stable", "ghcr.io/zaproxy/zaproxy")])
        self.assertCountEqual(images[2:], [mcp, zap])
        self.assertEqual((self.root / ".env").read_bytes(), before)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_ghcr_refuses_unpinned_or_unofficial_images(self):
        self.bootstrap()
        zap = self.settings()["ZAP_IMAGE"]
        for image in (zap.split("@")[0], "example.invalid/" + zap):
            with self.subTest(image=image):
                self.environment["ZAP_IMAGE"] = image
                self.assert_config_change_rejected(self.render_images(), "official ZAP image")

    def assert_config_change_rejected(self, result, message="changed after validation"):
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(message, result.stderr)
        self.assertEqual(result.stdout, "")

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_ghcr_cannot_redirect_storage(self):
        path = self.root / ".env"
        for name in ("MCP_DATA_VOLUME", "COMPOSE_PROJECT_NAME", "LOCAL_ZAP_WORKPLACE_FOLDER"):
            with self.subTest(name=name):
                prefix = f"./{'workspace' * 10} " if name == "LOCAL_ZAP_WORKPLACE_FOLDER" else ""
                path.write_text(name + "=" + prefix + "mcp${MCP_IMAGE_REPOSITORY:+-alternate}-queue\n")
                self.assert_config_change_rejected(self.render_images(), "storage settings")

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_release_must_keep_the_validated_tag_and_digest(self):
        self.bootstrap()
        zap = self.settings()["ZAP_IMAGE"].split("@")[0]
        for change in ("IMAGE_TAG=v0.0.0", f"ZAP_IMAGE={zap}@sha256:" + "0" * 64):
            with self.subTest(change=change):
                self.assert_config_change_rejected(self.render_images(ghcr=False, override=change))
        self.assert_config_change_rejected(self.render_images(override="IMAGE_TAG=v0.0.0"))

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_same_named_checkouts_get_separate_projects_and_sqlite_volumes(self):
        base = self.root
        projects = set()
        volumes = set()
        for parent in ("dev", "release"):
            self.root = base / parent / "mcp-zap-server"
            shutil.copytree(base / "bin", self.root / "bin")
            for name in (".env.example", "docker-compose.yml"):
                shutil.copy2(base / name, self.root / name)
            self.bootstrap("--workspace", str(self.root / "report files"))
            config = self.checked_storage_config()
            self.assertEqual(config["name"], self.settings()["COMPOSE_PROJECT_NAME"])
            projects.add(config["name"])
            volumes.add(config["volumes"]["mcp-data"]["name"])
        self.assertEqual(len(projects), 2)
        self.assertEqual(len(volumes), 2)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_project_and_custom_volume_survive_settings_reset(self):
        reports = self.root / "team's \"$reports\"\\"
        self.bootstrap("--workspace", str(reports))
        config = self.compose_config()
        project = config["name"]
        before_mounts = config["services"]["zap"]["volumes"]
        source = next(v["source"] for v in before_mounts if v["target"] == "/zap/wrk")
        self.assertTrue((reports / "zap-wrk").samefile(source.replace("$$", "$")))
        self.assertEqual(config["volumes"]["mcp-data"]["name"], f"{config['name']}_mcp-data")

        with (self.root / ".env").open("a") as settings:
            settings.write("MCP_DATA_VOLUME: my-scanner-data # keep $literal\n")
        self.bootstrap("--force")
        config = self.checked_storage_config()
        self.assertEqual(config["name"], project)
        self.assertEqual(config["volumes"]["mcp-data"]["name"], "my-scanner-data")
        self.assertEqual(config["services"]["zap"]["volumes"], before_mounts)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_storage_uses_compose_rules_even_with_unrelated_multiline_settings(self):
        self.environment["LC_ALL"] = "C"
        (self.root / ".env").write_text(
            "\u00a0MCP_DATA_VOLUME: saved-queue\nNOTE='first line\nsecond line'\n"
            'LOCAL_ZAP_WORKPLACE_FOLDER="./report files"\n'
        )
        self.assertEqual(self.checked_storage_config()["volumes"]["mcp-data"]["name"], "saved-queue")

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_storage_key_inside_multiline_value_cannot_select_a_volume(self):
        (self.root / ".env").write_text("NOTE='first line\nMCP_DATA_VOLUME=other\nlast line'\n")
        self.assert_config_change_rejected(self.render_images(), "storage settings")

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_legacy_project_keeps_the_directory_used_to_start_it(self):
        (self.root / ".env").write_text("MCP_API_KEY=legacy-key\n")
        with tempfile.TemporaryDirectory() as parent:
            alias = Path(parent) / "legacy-install"
            alias.symlink_to(self.root, target_is_directory=True)
            script = 'source "$1/bin/bootstrap-local.sh"; read_release_config; compose config --format json'
            config = json.loads(subprocess.check_output(
                ["bash", "-c", script, "test", str(alias)], cwd=self.root, env=self.environment, timeout=15,
            ))
            self.assertEqual(config["volumes"]["mcp-data"]["name"], "legacy-install_mcp-data")

    def test_reset_refuses_to_drop_a_variable_used_by_the_data_volume(self):
        path = self.root / ".env"
        original = b"DATA_PREFIX=private\nMCP_DATA_VOLUME=${DATA_PREFIX}-queue\n"
        path.write_bytes(original)
        self.bootstrap("--force", expected_error="literal names")
        self.assertEqual(path.read_bytes(), original)

    def test_start_rejects_ambiguous_queue_storage_before_creating_settings(self):
        self.environment.pop("DOCKER_CONTEXT", None)
        self.environment["DOCKER_HOST"] = f"unix://{self.root}/no-engine.sock"
        for key, value in (("MCP_DATA_VOLUME", ""), ("MCP_DATA_VOLUME", "other-queue"),
                           ("COMPOSE_PROJECT_NAME", ""), ("COMPOSE_PROJECT_NAME", "other-project"),
                           ("LOCAL_ZAP_WORKPLACE_FOLDER", ""), ("LOCAL_ZAP_WORKPLACE_FOLDER", "./other"),
                           ("COMPOSE_FILE", "custom.yml"), ("COMPOSE_ENV_FILES", "other.env")):
            self.environment[key] = value
            self.bootstrap("--start", expected_error=key)
            del self.environment[key]
        override = self.root / "docker-compose.override.yml"
        override.write_text("volumes:\n  mcp-data:\n    name: existing-queue\n")
        self.bootstrap("--start", expected_error=override.name)
        self.assertFalse((self.root / ".env").exists())

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_start_rejects_custom_compose_files_selected_in_dotenv(self):
        (self.root / "custom.yml").write_text("services: {}\n")
        for key in ("COMPOSE_FILE=", "COMPOSE_FILE: ", "\ufeffCOMPOSE_FILE="):
            with self.subTest(key=key):
                (self.root / ".env").write_text(f"{key}docker-compose.yml:custom.yml\n")
                self.bootstrap("--start", expected_error="COMPOSE_FILE")

    @unittest.skipUnless(DOCKER, "Resetting existing storage requires Docker Compose")
    def test_explicit_force_replaces_legacy_keys_with_personal_settings(self):
        (self.root / ".env").write_text(
            "MCP_API_KEY=legacy-key\nZAP_API_KEY=legacy-zap-key\n"
            f"{SIGNING_SECRET}=legacy-signing-key\n"
            "COMMENT_MCP_DATA_VOLUME=$RANDOM\nUNRELATED_COMPOSE_PROJECT_NAME=ignored\n"
        )
        self.bootstrap("--force")
        settings = self.settings()
        self.assertNotIn("COMPOSE_PROJECT_NAME", settings)
        self.assertRegex(settings["MCP_API_KEY"], r"^[a-f0-9]{64}$")
        self.assertRegex(settings["ZAP_API_KEY"], r"^[a-f0-9]{64}$")
        self.assertRegex(settings[SIGNING_SECRET], r"^[a-f0-9]{64}$")
        self.assertEqual(settings["MCP_BOOTSTRAP_CLIENT_SCOPES"], "*,zap:scan:queue:reconcile")
        self.assertNotIn("MCP_CLIENT_SCOPES", settings)
        self.assertNotIn("MCP_CLIENT_CONFIG_FILE", settings)
        self.assertEqual((self.root / ".env").stat().st_mode & 0o777, 0o600)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_direct_example_copy_does_not_add_scope_or_native_client_overrides(self):
        shutil.copy2(self.root / ".env.example", self.root / ".env")
        path = self.root / ".env"
        values = path.read_text()
        values = re.sub(r"^MCP_API_KEY=.*$", "MCP_API_KEY='literal-$-key'", values, flags=re.MULTILINE)
        values = re.sub(r"^MCP_CLIENT_ID=.*$", "MCP_CLIENT_ID=manual-client", values, flags=re.MULTILINE)
        path.write_text(values)
        # v0.19.0 left the project name to Compose.
        environment = self.checked_storage_config()["services"]["mcp-server"]["environment"]
        self.assertEqual(environment["MCP_CLIENT_ID"], "manual-client")
        self.assertEqual(environment["MCP_BOOTSTRAP_CLIENT_SCOPES"], "*")
        self.assertEqual(environment["MCP_BOOTSTRAP_OPERATOR_CLIENT_ID"], "")
        # Compose config can escape dollars for reuse as Compose input.
        self.assertEqual(environment["MCP_API_KEY"].replace("$$", "$"), "literal-$-key")
        self.assertNotIn("MCP_CLIENT_SCOPES", environment)
        for name in NATIVE_ALIASES:
            self.assertNotIn(name, environment)
        self.assertFalse((self.root / "zap-workplace").exists())

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_fresh_settings_grant_only_the_personal_client_reconciliation(self):
        self.bootstrap()
        settings = self.settings()
        services = self.compose_config()["services"]
        environment = services.pop("mcp-server")["environment"]
        self.assertEqual(environment["MCP_API_KEY"], settings["MCP_API_KEY"])
        self.assertEqual(environment[SIGNING_SECRET], settings[SIGNING_SECRET])
        self.assertNotIn(settings[SIGNING_SECRET], json.dumps(services))
        self.assertEqual(environment["MCP_CLIENT_ID"], "default-client")
        self.assertEqual(environment["MCP_BOOTSTRAP_OPERATOR_CLIENT_ID"], environment["MCP_CLIENT_ID"])
        self.assertEqual(environment["MCP_BOOTSTRAP_CLIENT_SCOPES"], "*,zap:scan:queue:reconcile")
        self.assertNotIn("MCP_SERVER_TOOLS_SURFACE", environment)
        self.assertNotIn("MCP_CLIENT_SCOPES", environment)
        for name in NATIVE_ALIASES:
            self.assertNotIn(name, environment)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_legacy_override_env_file_retains_native_clients_and_custom_settings(self):
        existing = b"MCP_API_KEY=legacy-key\nZAP_API_KEY=legacy-zap-key\n"
        (self.root / ".env").write_bytes(existing)
        clients = {
            "MCP_SERVER_AUTH_APIKEYS_0_CLIENTID": "reader",
            "MCP_SERVER_AUTH_APIKEYS_0_KEY": "reader-key",
            "MCP_SERVER_AUTH_APIKEYS_0_SCOPES_0": "zap:report:read",
            "MCP_SERVER_AUTH_APIKEYS_0_SCOPES_1": "mcp:tools:list",
            "MCP_SERVER_AUTH_APIKEYS_0_WORKSPACEID": "report-workspace",
            "MCP_SERVER_AUTH_APIKEYS_1_CLIENTID": "legacy-client",
            "MCP_SERVER_AUTH_APIKEYS_1_KEY": "second-key",
            "MCP_SERVER_AUTH_APIKEYS_1_WORKSPACEID": "legacy-workspace",
            "ZAP_TRACKING_LOST_OPERATOR_CLIENT_IDS": "operator-a,operator-b",
            "CUSTOM_SETTING": "preserve-me",
        }
        (self.root / "clients.env").write_text("".join(f"{name}={value}\n" for name, value in clients.items()))
        override = self.root / "custom-compose.yml"
        override.write_text("services:\n  mcp-server:\n    env_file:\n      - clients.env\n")
        self.bootstrap()
        environment = self.render_compose(override)
        for name, value in clients.items():
            self.assertEqual(environment[name], value, name)
        self.assertNotIn("MCP_SERVER_AUTH_APIKEYS_1_SCOPES", environment)
        self.assertEqual((self.root / ".env").read_bytes(), existing)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_legacy_override_env_file_retains_an_explicit_custom_json_client_list(self):
        (self.root / ".env").write_text("MCP_API_KEY=unused-key\nZAP_API_KEY=legacy-zap-key\n")
        configuration = json.dumps({"mcp": {"server": {"auth": {"apiKeys": [
            {"clientId": "reader", "key": "reader-key", "scopes": ["zap:report:read"],
             "workspaceId": "report-workspace"},
            {"clientId": "legacy-client", "key": "legacy-key", "workspaceId": "legacy-workspace"},
        ]}}}}, separators=(",", ":"))
        (self.root / "clients.env").write_text(f"SPRING_APPLICATION_JSON='{configuration}'\n")
        override = self.root / "custom-compose.yml"
        override.write_text("services:\n  mcp-server:\n    env_file:\n      - clients.env\n")
        environment = self.render_compose(override)
        self.assertEqual(json.loads(environment["SPRING_APPLICATION_JSON"]), json.loads(configuration))
        for name in NATIVE_ALIASES:
            self.assertNotIn(name, environment)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_custom_env_file_target_denies_are_not_shadowed_by_empty_defaults(self):
        settings = b"MCP_API_KEY=operator-key\nZAP_API_KEY=scanner-key\n"
        (self.root / ".env").write_bytes(settings)
        rules = "localhost,127.0.0.1,10.0.0.0/8,::1/128,*.blocked.invalid"
        policy_file = self.root / "target-policy.env"
        original = f"ZAP_URL_BLACKLIST={rules}\n".encode()
        policy_file.write_bytes(original)
        override = self.root / "target-policy-compose.yml"
        override.write_text("services:\n  mcp-server:\n    env_file:\n      - target-policy.env\n")

        environment = self.render_compose(override)

        self.assertEqual(environment["ZAP_URL_BLACKLIST"], rules)
        self.assertEqual(policy_file.read_bytes(), original)
        self.assertEqual((self.root / ".env").read_bytes(), settings)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_existing_key_and_identity_shell_overrides_still_apply(self):
        self.bootstrap()
        self.environment.update({
            "MCP_API_KEY": "shell-key",
            "MCP_CLIENT_ID": "shell-client",
            "MCP_BOOTSTRAP_CLIENT_SCOPES": "",
        })
        environment = self.render_compose()
        self.assertEqual(environment["MCP_API_KEY"], "shell-key")
        self.assertEqual(environment["MCP_CLIENT_ID"], "shell-client")
        self.assertEqual(environment["MCP_BOOTSTRAP_OPERATOR_CLIENT_ID"], "shell-client")
        self.assertEqual(environment["MCP_BOOTSTRAP_CLIENT_SCOPES"], "")
        self.assertNotIn("MCP_CLIENT_SCOPES", environment)
        for name in NATIVE_ALIASES:
            self.assertNotIn(name, environment)

    def render_compose(self, *override_files):
        return self.compose_config(*override_files)["services"]["mcp-server"]["environment"]

    def checked_storage_config(self):
        manual = self.compose_config(manual=True)
        script = """
            source bin/bootstrap-local.sh
            read_release_config
            # Later overrides must not redirect the storage selected at startup.
            export COMPOSE_PROJECT_NAME=other MCP_DATA_VOLUME=other LOCAL_ZAP_WORKPLACE_FOLDER=./other
            compose config --format json
        """
        managed = json.loads(subprocess.check_output(
            ["bash", "-c", script], cwd=self.root, env=self.environment, timeout=30,
        ))
        self.assertEqual(managed["name"], manual["name"])
        self.assertEqual(managed["volumes"], manual["volumes"])
        for service in ("mcp-server", "zap"):
            self.assertEqual(managed["services"][service]["volumes"], manual["services"][service]["volumes"])
        return manual

    def compose_config(self, *override_files, manual=False):
        # Configuration only: never starts containers or contacts a Docker daemon.
        arguments = [DOCKER, "compose"]
        if not manual:
            arguments.extend(["--project-directory", str(self.root), "--env-file", str(self.root / ".env"),
                              "-f", str(self.root / "docker-compose.yml")])
        for override in override_files:
            arguments.extend(["-f", str(override)])
        result = subprocess.run(
            [*arguments, "config", "--format", "json"],
            cwd=self.root,
            env=self.environment,
            text=True,
            capture_output=True,
            timeout=30,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)


if __name__ == "__main__":
    unittest.main()
