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
            if not name.startswith(("MCP_", "ZAP_", "JWT_", "LOCAL_ZAP_", "COMPOSE_", "POSTGRES_", "SPRING_"))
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
        keys = {
            settings["MCP_API_KEY"],
            settings["ZAP_API_KEY"],
            settings[SIGNING_SECRET],
            settings["POSTGRES_ADMIN_PASSWORD"],
            settings["POSTGRES_MIGRATOR_PASSWORD"],
            settings["POSTGRES_MCP_PASSWORD"],
            settings["POSTGRES_ZAP_OBSERVER_PASSWORD"],
        }
        self.assertEqual(len(keys), 7)
        for key in keys:
            self.assertRegex(key, r"^[a-f0-9]{64}$")
        self.assertEqual(settings["SPRING_PROFILES_ACTIVE"], "postgres")
        self.assertEqual(settings["SPRING_FLYWAY_ENABLED"], "false")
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
        postgres = settings["POSTGRES_IMAGE"]
        result = self.render_images()
        self.assertEqual(result.returncode, 0, result.stderr)
        images = result.stdout.splitlines()
        self.assertCountEqual(
            images[:4],
            [
                "ghcr.io/" + mcp,
                "ghcr.io/" + mcp,
                zap.replace("zaproxy/zap-stable", "ghcr.io/zaproxy/zaproxy"),
                postgres,
            ],
        )
        self.assertCountEqual(images[4:], [mcp, mcp, zap, postgres])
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
        for name in ("POSTGRES_DATA_VOLUME", "COMPOSE_PROJECT_NAME", "LOCAL_ZAP_WORKPLACE_FOLDER",
                     "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET", "POSTGRES_DB"):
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
    def test_same_named_checkouts_get_separate_projects_and_postgres_volumes(self):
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
            volumes.add(config["volumes"]["postgres-data"]["name"])
        self.assertEqual(len(projects), 2)
        self.assertEqual(len(volumes), 2)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_upgrade_preserves_custom_volume_database_workspace_and_all_keys(self):
        reports = self.root / "team's \"$reports\"\\"
        self.bootstrap("--workspace", str(reports))
        config = self.compose_config()
        project = config["name"]
        before_mounts = config["services"]["zap"]["volumes"]
        source = next(v["source"] for v in before_mounts if v["target"] == "/zap/wrk")
        self.assertTrue((reports / "zap-wrk").samefile(source.replace("$$", "$")))
        self.assertEqual(config["volumes"]["postgres-data"]["name"], f"{config['name']}_postgres-data")

        with (self.root / ".env").open("a") as settings:
            settings.write("POSTGRES_DATA_VOLUME: my-scanner-data # keep $literal\n")
            settings.write("POSTGRES_DB=existing_jobs\n")
        path = self.root / ".env"
        original = path.read_bytes()
        self.bootstrap("--force", expected_error="existing .env")
        self.bootstrap()
        self.assertEqual(path.read_bytes(), original)
        self.assertEqual(self.preflight().returncode, 0)
        config = self.checked_storage_config()
        for service, key in (("bootstrap", "MCPZAP_BOOTSTRAP_POSTGRES_URL"),
                             ("zap", "MCPZAP_OBSERVATION_POSTGRES_URL"),
                             ("mcp-server", "ZAP_SCAN_JOBS_STORE_POSTGRES_URL")):
            self.assertEqual(config["services"][service]["environment"][key],
                             "jdbc:postgresql://postgres:5432/existing_jobs")
        self.assertEqual(config["name"], project)
        self.assertEqual(config["volumes"]["postgres-data"]["name"], "my-scanner-data")
        self.assertEqual(config["services"]["zap"]["volumes"], before_mounts)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_storage_uses_compose_rules_even_with_unrelated_multiline_settings(self):
        self.environment["LC_ALL"] = "C"
        (self.root / ".env").write_text(
            "\u00a0POSTGRES_DATA_VOLUME: saved-queue\nNOTE='first line\nsecond line'\n"
            'LOCAL_ZAP_WORKPLACE_FOLDER="./report files"\n'
        )
        self.assertEqual(self.checked_storage_config()["volumes"]["postgres-data"]["name"], "saved-queue")

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_storage_key_inside_multiline_value_cannot_select_a_volume(self):
        (self.root / ".env").write_text("NOTE='first line\nPOSTGRES_DATA_VOLUME=other\nlast line'\n")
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
            self.assertEqual(config["volumes"]["postgres-data"]["name"], "legacy-install_postgres-data")

    def test_reset_refuses_to_drop_a_variable_used_by_the_data_volume(self):
        path = self.root / ".env"
        original = b"DATA_PREFIX=private\nPOSTGRES_DATA_VOLUME=${DATA_PREFIX}-queue\n"
        path.write_bytes(original)
        self.bootstrap("--force", expected_error="existing .env")
        self.assertEqual(path.read_bytes(), original)

    def test_missing_settings_do_not_rekey_an_existing_workspace(self):
        marker = self.root / "zap-workplace/zap-home/mcpzap-state/instance-id"
        marker.parent.mkdir(parents=True)
        marker.write_text("original-instance")
        self.bootstrap(expected_error="existing ZAP workspace")
        self.assertFalse((self.root / ".env").exists())
        self.assertEqual(marker.read_text(), "original-instance")

    def test_existing_instance_requires_its_original_owned_postgres_volume(self):
        self.bootstrap()
        marker = self.root / "zap-workplace/zap-home/mcpzap-state/instance-id"
        marker.parent.mkdir()
        marker.write_text("existing")
        # Isolate the Docker inventory without starting services or touching real volumes.
        script = """
            source bin/bootstrap-local.sh
            project=original
            pg_volume=custom-volume
            workspace=./zap-workplace
            docker() {
                case "$1" in
                    ps) return 0 ;;
                    volume) echo "$VOLUME_ROW" ;;
                    *) exit 2 ;;
                esac
            }
            check_storage
        """
        for row, allowed in (("", False), ("custom-volume other postgres-data", False),
                             ("custom-volume original postgres-data", True)):
            with self.subTest(row=row):
                result = subprocess.run(["bash", "-c", script], cwd=self.root, capture_output=True,
                                        env={**self.environment, "VOLUME_ROW": row}, timeout=5)
                self.assertEqual(result.returncode == 0, allowed)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_fresh_source_and_release_use_matching_bootstrap_and_server_images(self):
        for name in ("dev.sh", "docker-compose.dev.yml"):
            shutil.copy2(ROOT / name, self.root / name)
        # Only config is delegated to Compose. Never pull, build or start real containers.
        wrapper = self.root / "bin/docker"
        wrapper.write_text("""#!/bin/bash
set -eu
case "$1" in
  info|ps|volume) exit 0 ;;
  image) exit 1 ;;
  pull) echo "$*" >> calls; exit "$PULL_STATUS" ;;
  compose)
    if [[ "$2" == up && "$3" == --help ]]; then echo --wait-timeout; exit; fi
    args=()
    for arg in "$@"; do
      case "$arg" in
        up) echo up >> calls; exec "$REAL_DOCKER" "${args[@]}" config --format json > model ;;
        build) echo build >> calls; exit 0 ;;
        config) exec "$REAL_DOCKER" "$@" ;;
      esac
      args+=("$arg")
    done ;;
esac
exit 2
""")
        doctor = self.root / "bin/self-serve-doctor.sh"
        doctor.write_text("#!/bin/bash\necho doctor >> calls\n")
        for stub in (wrapper, doctor):
            stub.chmod(0o700)
        self.environment.update(PATH=f"{self.root / 'bin'}:{self.environment['PATH']}",
                                REAL_DOCKER=DOCKER, PULL_STATUS="1")
        tag = "v" + json.loads((ROOT / "plugins/mcp-zap-connect/plugin.json").read_text())["version"]
        calls = self.root / "calls"
        settings = self.root / ".env"
        for registry, option in (("", []), ("ghcr.io/", ["--ghcr"])):
            image = f"{registry}dtkmn/mcp-zap-server:{tag}"
            calls.write_text("")
            self.bootstrap("--start", *option, expected_error="./dev.sh")
            self.assertEqual(calls.read_text().splitlines(), [f"pull --quiet {image}"])
            self.assertFalse(settings.exists())
        calls.write_text("")
        result = subprocess.run(["bash", "dev.sh"], cwd=self.root, env=self.environment,
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls.read_text().splitlines(), ["build", "up", "doctor"])
        services = json.loads((self.root / "model").read_text())["services"]
        for name in ("bootstrap", "mcp-server"):
            self.assertEqual(services[name]["image"], "mcp-zap-server:dev")
            self.assertEqual(services[name]["pull_policy"], "never")
        self.assertIn("build", services["mcp-server"])
        private = settings.read_bytes()
        self.assertEqual(self.settings()["IMAGE_TAG"], tag)
        self.environment["PULL_STATUS"] = "0"
        for registry, option in (("", []), ("ghcr.io/", ["--ghcr"])):
            image = f"{registry}dtkmn/mcp-zap-server:{tag}"
            calls.write_text("")
            self.bootstrap("--start", *option)
            self.assertEqual(calls.read_text().splitlines(), [f"pull --quiet {image}", "up", "doctor"])
            services = json.loads((self.root / "model").read_text())["services"]
            for name in ("bootstrap", "mcp-server"):
                self.assertEqual(services[name]["image"], image)
            self.assertEqual(settings.read_bytes(), private)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_source_build_checks_upgrade_before_starting_containers(self):
        for name in ("dev.sh", "docker-compose.dev.yml"):
            shutil.copy2(ROOT / name, self.root / name)
        self.bootstrap()
        path = self.root / ".env"
        original = path.read_bytes()
        # Permit real Compose rendering only. Replace startup with a render of the
        # exact dev override so this test can never start a local service.
        wrapper = self.root / "bin/docker"
        wrapper.write_text("""#!/bin/bash
set -eu
case "$1" in
  ps) echo "$CONTAINER_ROW" ;;
  volume) exit 0 ;;
  compose)
    args=()
    for arg in "$@"; do
      if [[ "$arg" == build ]]; then exit 0; fi
      if [[ "$arg" == up ]]; then
        "$REAL_DOCKER" "${args[@]}" config --quiet
        exit 42
      fi
      args+=("$arg")
    done
    exec "$REAL_DOCKER" "$@" ;;
  *) exit 2 ;;
esac
""")
        wrapper.chmod(0o700)
        project = self.settings()["COMPOSE_PROJECT_NAME"]
        checkout = self.root.resolve()
        env = {**self.environment, "REAL_DOCKER": DOCKER,
               "CONTAINER_ROW": f"{project}|{checkout}|{checkout}/docker-compose.yml",
               "PATH": f"{self.root / 'bin'}:{self.environment['PATH']}"}
        for extra, expected in ((b"", 42), (b"POSTGRES_ADMIN_PASSWORD=\n", 1),
                                (b"SPRING_PROFILES_ACTIVE='prod, sqlite'\n", 1),
                                (b"ZAP_SCAN_JOBS_STORE_BACKEND=sqlite\n", 1),
                                (b"IMAGE_TAG=v0.19.0\n", 1),
                                (b"ZAP_SCAN_JOBS_STORE_POSTGRES_URL=jdbc:postgresql://other/db\n", 1)):
            with self.subTest(expected=expected, setting=extra.split(b"=")[0]):
                path.write_bytes(original + extra)
                result = subprocess.run(["bash", "dev.sh"], cwd=self.root, env=env,
                                        capture_output=True, text=True, timeout=20)
                self.assertEqual(result.returncode, expected, result.stderr)
                self.assertEqual(path.read_bytes(), original + extra)
        # A newer shell must not hide an older installation's image or storage profile.
        for key, previous in (("IMAGE_TAG", "v0.19.0"), ("SPRING_PROFILES_ACTIVE", "sqlite")):
            path.write_bytes(original)
            current = self.settings()[key]
            settings = original + f"{key}={previous}\n".encode()
            path.write_bytes(settings)
            result = subprocess.run(["bash", "dev.sh"], cwd=self.root, env={**env, key: current},
                                    capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn(key, result.stderr)
            self.assertEqual(path.read_bytes(), settings)
        path.write_bytes(original)
        env["CONTAINER_ROW"] += f",{checkout}/unrelated-override.yml"
        conflict = subprocess.run(["bash", "dev.sh"], cwd=self.root, env=env,
                                  capture_output=True, text=True, timeout=20)
        self.assertEqual(conflict.returncode, 1)
        self.assertIn("ownership conflict", conflict.stderr)

    def test_shell_overrides_cannot_mask_existing_store_or_credentials(self):
        path = self.root / ".env"
        original = b"ZAP_SCAN_JOBS_STORE_POSTGRES_URL=jdbc:postgresql://original/db\n"
        path.write_bytes(original)
        for key in ("ZAP_SCAN_JOBS_STORE_POSTGRES_URL", "POSTGRES_DB", "POSTGRES_ADMIN_PASSWORD",
                    "MCP_API_KEY", SIGNING_SECRET, "ZAP_SCAN_JOBS_STORE_POSTGRES_TABLE_NAME"):
            with self.subTest(key=key):
                self.environment[key] = ""
                self.bootstrap("--start", expected_error=key)
                del self.environment[key]
                self.assertEqual(path.read_bytes(), original)

    def test_start_rejects_ambiguous_queue_storage_before_creating_settings(self):
        self.environment.pop("DOCKER_CONTEXT", None)
        self.environment["DOCKER_HOST"] = f"unix://{self.root}/no-engine.sock"
        for key, value in (("POSTGRES_DATA_VOLUME", ""), ("POSTGRES_DATA_VOLUME", "other-queue"),
                           ("COMPOSE_PROJECT_NAME", ""), ("COMPOSE_PROJECT_NAME", "other-project"),
                           ("LOCAL_ZAP_WORKPLACE_FOLDER", ""), ("LOCAL_ZAP_WORKPLACE_FOLDER", "./other"),
                           ("COMPOSE_FILE", "custom.yml"), ("COMPOSE_ENV_FILES", "other.env")):
            self.environment[key] = value
            self.bootstrap("--start", expected_error=key)
            del self.environment[key]
        override = self.root / "docker-compose.override.yml"
        override.write_text("volumes:\n  postgres-data:\n    name: existing-queue\n")
        self.bootstrap("--start", expected_error=override.name)
        self.assertFalse((self.root / ".env").exists())

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_start_rejects_custom_compose_files_selected_in_dotenv(self):
        (self.root / "custom.yml").write_text("services: {}\n")
        for key in ("COMPOSE_FILE=", "COMPOSE_FILE: ", "\ufeffCOMPOSE_FILE="):
            with self.subTest(key=key):
                (self.root / ".env").write_text(f"{key}docker-compose.yml:custom.yml\n")
                self.bootstrap("--start", expected_error="COMPOSE_FILE")

    def legacy_settings(self):
        # Compose interpolates these disposable values from the test process only.
        names = ("MCP_API_KEY", "ZAP_API_KEY", "POSTGRES_ADMIN_PASSWORD", "POSTGRES_MIGRATOR_PASSWORD",
                 "POSTGRES_MCP_PASSWORD", "POSTGRES_ZAP_OBSERVER_PASSWORD")
        self.environment.update({f"FIXTURE_{i}": f"legacy-value-{i}" for i in range(len(names))})
        return "".join(f"{name}=${{FIXTURE_{i}}}\n" for i, name in enumerate(names))

    def test_force_cannot_replace_legacy_keys_or_silently_switch_database(self):
        path = self.root / ".env"
        self.environment["FIXTURE_SIGNER"] = "legacy-signing-key"
        original = (self.legacy_settings() +
            "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET=${FIXTURE_SIGNER}\n"
            "ZAP_SCAN_JOBS_STORE_POSTGRES_URL=jdbc:postgresql://original/db\n"
        ).encode()
        path.write_bytes(original)
        result = self.bootstrap("--force", "--start", expected_error="existing .env")
        self.assertEqual(path.read_bytes(), original)
        self.assertNotIn("legacy-signing-key", result.stderr + result.stdout)
        self.assertFalse((self.root / "zap-workplace").exists())

    def preflight(self):
        return subprocess.run(
            ["bash", "-c", "source bin/bootstrap-local.sh; read_storage_settings; validate_upgrade"],
            cwd=self.root, env=self.environment, timeout=15, capture_output=True, text=True,
        )

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_incomplete_or_conflicting_upgrades_fail_before_start_without_leaking_settings(self):
        self.bootstrap()
        path = self.root / ".env"
        size = path.stat().st_size
        secret = self.settings()[SIGNING_SECRET]
        self.environment["FIXTURE_OVERRIDE"] = "other-secret"
        self.environment.pop("DOCKER_CONTEXT", None)
        self.environment["DOCKER_HOST"] = f"unix://{self.root}/no-engine.sock"
        for setting in ("POSTGRES_ADMIN_PASSWORD=", "POSTGRES_MCP_PASSWORD=", "POSTGRES_MIGRATOR_PASSWORD=",
                        "POSTGRES_ZAP_OBSERVER_PASSWORD=", "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET=",
                        "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET='   '",
                        "ZAP_API_KEY=", "MCP_API_KEY=", "POSTGRES_MCP_PASSWORD=your-secure-postgres-mcp-password-here",
                        "ZAP_SCAN_JOBS_STORE_POSTGRES_URL=jdbc:postgresql://other/db",
                        "ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME=other",
                        "ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD=${FIXTURE_OVERRIDE}",
                        "ZAP_SCAN_JOBS_STORE_POSTGRES_TABLE_NAME=another_queue",
                        "SPRING_PROFILES_ACTIVE=sqlite", "ZAP_SCAN_QUEUE_STORE_BACKEND=sqlite",
                        "ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY=/older/queue",
                        "SPRING_FLYWAY_ENABLED=true\nSPRING_FLYWAY_URL=jdbc:postgresql://other/db"):
            with self.subTest(key=setting.split("=")[0]):
                # Vary only the override, without copying generated credentials back to disk.
                with path.open("r+b") as settings:
                    settings.seek(size)
                    settings.truncate()
                    settings.write(("\n" + setting + "\n").encode())
                before = path.read_bytes()
                result = self.bootstrap("--start", expected_error="existing")
                self.assertNotIn("IMAGE_TAG", result.stderr)
                self.assertEqual(path.read_bytes(), before)
                for value in (secret, "other-secret", "jdbc:postgresql://other/db"):
                    self.assertNotIn(value, result.stdout + result.stderr)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_upgrade_preserves_existing_jwt_signing_fallback_only_when_dedicated_key_is_absent(self):
        path = self.root / ".env"
        original = self.legacy_settings()
        self.environment["FIXTURE_JWT"] = "original-fallback-key"
        fallback = "JWT_SECRET=${FIXTURE_JWT}\n"
        path.write_text(original + fallback)
        self.assertEqual(self.preflight().returncode, 0)
        for override in (fallback + "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET=",
                         fallback + "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET='   '",
                         "JWT_SECRET='   '", "JWT_SECRET=your-secure-jwt-secret-here",
                         "NOTE='line one\nMCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET=not-a-key\nline three'",
                         "NOTE='line one\nJWT_SECRET=not-a-key\nline three'"):
            with self.subTest(setting=override):
                path.write_text(original + override + "\n")
                self.assertNotEqual(self.preflight().returncode, 0)

    @unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
    def test_old_image_cannot_start_a_new_database_bootstrap(self):
        self.bootstrap()
        path = self.root / ".env"
        original = path.read_bytes() + b"\nIMAGE_TAG=v0.19.0\n"
        path.write_bytes(original)
        self.environment.pop("DOCKER_CONTEXT", None)
        self.environment["DOCKER_HOST"] = f"unix://{self.root}/no-engine.sock"
        self.bootstrap("--start", expected_error="IMAGE_TAG")
        self.assertEqual(path.read_bytes(), original)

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
        # Least-privilege database secret separation across containers.
        self.assertEqual(environment["ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME"], "mcp_runtime")
        self.assertEqual(environment["ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD"], settings["POSTGRES_MCP_PASSWORD"])
        for forbidden in (settings["POSTGRES_ADMIN_PASSWORD"], settings["POSTGRES_MIGRATOR_PASSWORD"],
                          settings["POSTGRES_ZAP_OBSERVER_PASSWORD"]):
            self.assertNotIn(forbidden, json.dumps(environment))
        zap_env = services["zap"]["environment"]
        self.assertEqual(zap_env["MCPZAP_OBSERVATION_POSTGRES_USERNAME"], "mcp_zap_observer")
        self.assertEqual(zap_env["MCPZAP_OBSERVATION_POSTGRES_PASSWORD"], settings["POSTGRES_ZAP_OBSERVER_PASSWORD"])
        for forbidden in (settings["POSTGRES_ADMIN_PASSWORD"], settings["POSTGRES_MIGRATOR_PASSWORD"],
                          settings["POSTGRES_MCP_PASSWORD"]):
            self.assertNotIn(forbidden, json.dumps(zap_env))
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
            export COMPOSE_PROJECT_NAME=other POSTGRES_DATA_VOLUME=other LOCAL_ZAP_WORKPLACE_FOLDER=./other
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
