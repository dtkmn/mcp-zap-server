import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ROOT / "docker-compose.yml"
DOCKER = shutil.which("docker")


def render_config(compose_file=COMPOSE, *overlays, **settings):
    env = {
        key: value for key, value in os.environ.items()
        if not key.startswith(("MCP_", "ZAP_", "JWT_", "LOCAL_ZAP_", "COMPOSE_"))
    }
    example_env = compose_file.with_name(".env.example")
    command = [DOCKER, "compose", "--env-file", example_env if example_env.exists() else os.devnull]
    for source in (compose_file, *overlays):
        command.extend(["-f", source])
    command.extend(["config", "--format", "json"])
    return json.loads(subprocess.check_output(command, cwd=ROOT, env={**env, **settings}, timeout=30))


@unittest.skipUnless(DOCKER, "Docker Compose is required for configuration rendering")
class ComposeAutomationConfigurationTest(unittest.TestCase):
    def assert_mcp_settings(self, expected, compose_file=COMPOSE, **settings):
        env = render_config(compose_file, **settings)["services"]["mcp-server"]["environment"]
        for key, value in expected.items():
            self.assertEqual(env.get(key), value, key)

    def test_zap_api_is_internal_to_the_mcp_control_network(self):
        config = render_config(COMPOSE_PROFILES="demos")
        self.assert_private_listener(config, ("juice-shop", "petstore"))

    def assert_report_policy(self, services, expected):
        for name, value in expected.items():
            self.assertEqual(services["mcp-server"]["environment"][name], value)
            self.assertNotIn(name, services["zap"]["environment"])
        self.assertEqual(services["mcp-server"]["environment"]["ZAP_SCAN_JOBS_STORE_POSTGRES_URL"],
                         services["zap"]["environment"]["MCPZAP_OBSERVATION_POSTGRES_URL"])

    def test_only_mcp_controls_report_policy_overrides(self):
        override = {"ZAP_REPORT_AUTO_SAVE": "false", "ZAP_REPORT_RETENTION_DAYS": "3",
                    "ZAP_REPORT_STORAGE_BUDGET_MIB": "512"}
        self.assert_report_policy(render_config(**override)["services"], override)

    def test_example_targets_are_isolated_from_the_zap_api(self):
        ec2 = ROOT / "examples/aws-ec2/compose.yaml"
        actions = ROOT / ".github/actions/zap-security-gate/docker-compose.ci.yml"
        settings = {
            "MCP_ZAP_IMAGE": "example.invalid/mcp-zap-server:fixture",
            "MCP_SERVER_IMAGE": "example.invalid/mcp-zap-server:fixture",
            "LOCAL_ZAP_WORKSPACE_FOLDER": "/tmp/compose-render-fixture",
            "MCP_API_KEY": "example-mcp-key",
            "ZAP_API_KEY": "example-zap-key",
            "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET": "example-signing-secret",
            "POSTGRES_ADMIN_PASSWORD": "example-pg-admin-password",
            "POSTGRES_MIGRATOR_PASSWORD": "example-pg-migrator-password",
            "POSTGRES_MCP_PASSWORD": "example-pg-mcp-password",
            "POSTGRES_ZAP_OBSERVER_PASSWORD": "example-pg-observer-password",
        }
        for source, overlays, targets in (
                (ec2, (), ("smoke-target",)),
                (actions, (ROOT / ".github/zap/docker-compose.juice-shop.yml",), ("juice-shop",)),
                (actions, (ROOT / "examples/github-actions/docker-compose.app-under-test.yml",), ("app",))):
            with self.subTest(source=source, targets=targets):
                policy = {"ZAP_REPORT_AUTO_SAVE": "false", "ZAP_REPORT_RETENTION_DAYS": "3",
                          "ZAP_REPORT_STORAGE_BUDGET_MIB": "512"}
                config = render_config(source, *overlays, **settings, **policy)
                self.assert_private_listener(config, targets)
                if source == actions:
                    self.assert_database_mount(config, "tmpfs")
                else:
                    self.assert_database_mount(config, "volume", "postgres-data")
                for name, value in policy.items():
                    self.assertEqual(config["services"]["mcp-server"]["environment"][name], value)

    def assert_database_mount(self, config, expected_type, source=None):
        mounts = [mount for mount in config["services"]["postgres"]["volumes"]
                  if mount["target"] == "/var/lib/postgresql/data"]
        self.assertEqual([mount["type"] for mount in mounts], [expected_type])
        self.assertEqual(mounts[0].get("source"), source)

    def test_actions_override_replaces_the_temporary_database_mount(self):
        # Compose must replace the temporary mount by target, not append a second mount.
        action = ROOT / ".github/actions/zap-security-gate/docker-compose.ci.yml"
        with tempfile.TemporaryDirectory() as directory:
            overlay = Path(directory) / "database.yml"
            overlay.write_text("""services:
  postgres:
    volumes:
      - retained:/var/lib/postgresql/data
volumes:
  retained: {}
""")
            config = render_config(action, overlay, LOCAL_ZAP_WORKSPACE_FOLDER=directory,
                                   MCP_SERVER_IMAGE="example.invalid/mcp-zap-server:fixture",
                                   MCP_API_KEY="fixture", ZAP_API_KEY="fixture")
        self.assert_database_mount(config, "volume", "retained")

    def assert_private_listener(self, config, targets):
        services = config["services"]
        zap = services["zap"]
        self.assertFalse(zap.get("ports"))
        command = zap["command"]
        listener = command[command.index("-host") + 1]
        self.assertEqual(services["mcp-server"]["environment"]["ZAP_API_URL"], listener)
        self.assertIn(listener, zap["networks"]["zap-control"]["aliases"])
        self.assertIn(f"{listener}:8090/", " ".join(zap["healthcheck"]["test"]))
        control_members = {
            name for name, service in services.items()
            if "zap-control" in service.get("networks", {})
        }
        self.assertEqual(control_members, {"mcp-server", "zap"})
        control = config["networks"]["zap-control"]
        self.assertTrue(control["internal"])
        self.assertFalse(control.get("enable_ipv6", False))
        self.assertEqual(control["driver_opts"]["com.docker.network.bridge.inhibit_ipv4"], "true")
        zap_networks = set(zap["networks"])
        for target in targets:
            self.assertTrue(zap_networks.intersection(services[target].get("networks", {})), target)
            self.assertNotIn("ZAP_API_KEY", services[target].get("environment", {}))

    def test_default_installation(self):
        config = render_config()
        services = config["services"]
        with self.subTest(check="core services and published port"):
            self.assertEqual(set(services), {"mcp-server", "zap", "bootstrap", "postgres"})
            self.assertEqual([str(p["published"]) for s in services.values() for p in s.get("ports", [])], ["7456"])
            self.assertFalse(services["postgres"].get("ports"))
        with self.subTest(check="private database network"):
            self.assert_database_mount(config, "volume", "postgres-data")
            db_network = config["networks"]["mcp-db"]
            self.assertTrue(db_network["internal"])
            self.assertFalse(db_network.get("enable_ipv6", False))
            self.assertEqual(db_network["driver_opts"]["com.docker.network.bridge.inhibit_ipv4"], "true")
            db_members = {name for name, svc in services.items() if "mcp-db" in svc.get("networks", {})}
            self.assertEqual(db_members, {"postgres", "bootstrap", "mcp-server", "zap"})
        with self.subTest(check="report policy"):
            self.assert_report_policy(services, {"ZAP_REPORT_AUTO_SAVE": "auto", "ZAP_REPORT_RETENTION_DAYS": "",
                                                 "ZAP_REPORT_STORAGE_BUDGET_MIB": ""})
        environment = services["mcp-server"]["environment"]
        with self.subTest(check="auth session lifetime"):
            self.assertEqual(environment["MCP_AUTH_SESSION_TTL"], "30m")
        with self.subTest(check="automation paths"):
            self.assert_automation_paths(environment, "/zap/wrk", "default-client")

    def test_custom_auth_session_lifetime_reaches_the_mcp_replica(self):
        self.assert_mcp_settings({"MCP_AUTH_SESSION_TTL": "15m"}, MCP_AUTH_SESSION_TTL="15m")

    def assert_automation_paths(self, environment, root, client):
        automation = f"{root}/workspaces/{client}/automation"
        self.assertEqual(environment["ZAP_REPORT_DIRECTORY"], root)
        self.assertEqual(environment["ZAP_AUTOMATION_LOCAL_DIRECTORY"], automation)
        self.assertEqual(environment["ZAP_AUTOMATION_ZAP_DIRECTORY"], automation)

    def test_custom_client_and_report_root_drive_both_automation_paths(self):
        config = render_config(MCP_CLIENT_ID="build-client", ZAP_REPORT_DIRECTORY="/zap/wrk/reports")
        self.assert_automation_paths(config["services"]["mcp-server"]["environment"], "/zap/wrk/reports", "build-client")

    def test_explicit_directory_settings_reach_the_container(self):
        settings = {
            "ZAP_AUTOMATION_LOCAL_DIRECTORY": "/zap/wrk/workspaces/default-client/local-plans",
            "ZAP_AUTOMATION_ZAP_DIRECTORY": "/zap/wrk/workspaces/default-client/zap-plans",
        }
        self.assert_mcp_settings(settings, **settings)

    def test_root_and_ec2_compose_forward_independent_crawl_limits(self):
        ec2 = ROOT / "examples/aws-ec2/compose.yaml"
        ec2_settings = {
            "MCP_API_KEY": "ci-only-mcp-key",
            "ZAP_API_KEY": "ci-only-zap-key",
            "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET": "ci-only-signing-secret",
            "POSTGRES_ADMIN_PASSWORD": "ci-only-pg-admin-password",
            "POSTGRES_MIGRATOR_PASSWORD": "ci-only-pg-migrator-password",
            "POSTGRES_MCP_PASSWORD": "ci-only-pg-mcp-password",
            "POSTGRES_ZAP_OBSERVER_PASSWORD": "ci-only-pg-observer-password",
            "MCP_ZAP_IMAGE": "example.invalid/mcp-zap-server@sha256:" + "0" * 64,
        }
        defaults = {"ZAP_SPIDER_MAX_DEPTH": "10", "ZAP_SPIDER_MAX_CHILDREN": "1000"}
        for compose_file, settings in ((COMPOSE, {}), (ec2, ec2_settings)):
            with self.subTest(compose=compose_file.name, source="example environment"):
                self.assert_mcp_settings(defaults, compose_file, **settings)
            with self.subTest(compose=compose_file.name, source="Compose fallbacks"):
                self.assert_mcp_settings(defaults, compose_file, **settings,
                                         ZAP_SPIDER_MAX_DEPTH="", ZAP_SPIDER_MAX_CHILDREN="")
            for depth, children in (("1", "8"), ("0", "4"), ("2", "0"), ("10", "10")):
                with self.subTest(compose=compose_file.name, depth=depth, children=children):
                    limits = {"ZAP_SPIDER_MAX_DEPTH": depth, "ZAP_SPIDER_MAX_CHILDREN": children}
                    self.assert_mcp_settings(limits, compose_file, **settings, **limits)


if __name__ == "__main__":
    unittest.main()
