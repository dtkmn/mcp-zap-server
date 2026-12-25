import json
import os
from pathlib import Path
import shutil
import subprocess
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
        }
        for source, overlays, targets in (
                (ec2, (), ("smoke-target",)),
                (actions, (ROOT / ".github/zap/docker-compose.juice-shop.yml",), ("juice-shop",)),
                (actions, (ROOT / "examples/github-actions/docker-compose.app-under-test.yml",), ("app",))):
            with self.subTest(source=source, targets=targets):
                self.assert_private_listener(render_config(source, *overlays, **settings), targets)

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

    def test_default_install_requires_only_the_core_services_and_mcp_port(self):
        services = render_config()["services"]
        self.assertEqual(set(services), {"mcp-server", "zap"})
        self.assertEqual([str(p["published"]) for s in services.values() for p in s.get("ports", [])], ["7456"])

    def test_client_and_report_root_drive_both_automation_paths(self):
        for settings in ({}, {"MCP_CLIENT_ID": "build-client", "ZAP_REPORT_DIRECTORY": "/zap/wrk/reports"}):
            with self.subTest(settings=settings):
                root = settings.get("ZAP_REPORT_DIRECTORY", "/zap/wrk")
                client = settings.get("MCP_CLIENT_ID", "default-client")
                automation = f"{root}/workspaces/{client}/automation"
                expected = {
                    "ZAP_REPORT_DIRECTORY": root,
                    "ZAP_AUTOMATION_LOCAL_DIRECTORY": automation,
                    "ZAP_AUTOMATION_ZAP_DIRECTORY": automation,
                }
                self.assert_mcp_settings(expected, **settings)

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
            "MCP_ZAP_IMAGE": "example.invalid/mcp-zap-server@sha256:" + "0" * 64,
        }
        for compose_file, settings in ((COMPOSE, {}), (ec2, ec2_settings)):
            for depth, children in (("1", "8"), ("0", "4"), ("2", "0")):
                with self.subTest(compose=compose_file.name, depth=depth, children=children):
                    limits = {"ZAP_SPIDER_MAX_DEPTH": depth, "ZAP_SPIDER_MAX_CHILDREN": children}
                    self.assert_mcp_settings(limits, compose_file, **settings, **limits)


if __name__ == "__main__":
    unittest.main()
