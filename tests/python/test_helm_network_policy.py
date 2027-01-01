import json
from pathlib import Path
import shutil
import subprocess
import unittest

from test_helm_migrations import MIGRATION_SETTINGS
from test_helm_security import find_resource, parse_manifests


ROOT = Path(__file__).resolve().parents[2]
CHART = ROOT / "helm" / "mcp-zap-server"
HELM = shutil.which("helm")
EXPLICIT_PEERS = [
    {
        "namespaceSelector": {
            "matchLabels": {"kubernetes.io/metadata.name": "edge-system"}
        },
        "podSelector": {"matchLabels": {"app": "ingress-controller"}},
    },
    {"ipBlock": {"cidr": "203.0.113.0/24"}},
]


@unittest.skipUnless(HELM, "Helm is required for chart rendering tests")
class HelmMcpNetworkPolicyTest(unittest.TestCase):
    def render_policy(self, *arguments, expected_error=None):
        result = subprocess.run(
            [
                HELM,
                "template",
                "network-policy-test",
                str(CHART),
                "--values",
                str(CHART / "values-ci.yaml"),
                *arguments,
            ],
            cwd=ROOT,
            text=True,
            capture_output=True,
            timeout=30,
        )
        if expected_error:
            self.assertNotEqual(result.returncode, 0, "Unsafe managed ZAP configuration rendered")
            self.assertIn(expected_error, result.stderr)
            return None
        self.assertEqual(result.returncode, 0, result.stderr)
        return parse_manifests(result.stdout)

    def test_managed_zap_rejects_network_exposure_and_selector_overrides(self):
        for setting, value in (
            ("zap.service.type", "LoadBalancer"),
            ("zap.service.type", "NodePort"),
            ("networkPolicy.zap.enabled", False),
            ("networkPolicy.zap.enabled", "false"),
            ("networkPolicy.zap.extraIngress", EXPLICIT_PEERS),
            ("networkPolicy.zap.extraIngress", [{"podSelector": {}}]),
        ):
            with self.subTest(setting=setting, value=value):
                self.render_policy("--set-json", setting + "=" + json.dumps(value), expected_error=setting)
        for key in ("app.kubernetes.io/name", "app.kubernetes.io/instance", "mcp-zap-server.io/zap-client"):
            with self.subTest(key=key):
                self.render_policy("--set-json", "podLabels=" + json.dumps({key: "custom"}), expected_error=key)

    def test_only_mcp_pods_match_the_managed_zap_ingress_peer(self):
        for name in ("mcp-server", "zap-proxy"):
            with self.subTest(nameOverride=name):
                resources = self.render_policy(
                    *MIGRATION_SETTINGS, "--is-upgrade", "--set", "nameOverride=" + name,
                    "--set", "zap.service.targetPort=8181", "--set", "podLabels.team=example",
                )
                policy = find_resource(resources, "NetworkPolicy", component="zap-proxy")["spec"]
                service = find_resource(resources, "Service", component="zap-proxy")["spec"]
                self.assertEqual(service["type"], "ClusterIP")
                self.assertEqual(policy["podSelector"], {"matchLabels": service["selector"]})
                self.assertCountEqual(policy["policyTypes"], ["Ingress", "Egress"])
                mcp = find_resource(resources, "Deployment", component="mcp-server")["spec"]
                client = dict(mcp["selector"]["matchLabels"])
                self.assertNotIn("mcp-zap-server.io/zap-client", client)
                client["mcp-zap-server.io/zap-client"] = "true"
                self.assertEqual(policy["ingress"], [{
                    "from": [{"podSelector": {"matchLabels": client}}],
                    "ports": [{"protocol": "TCP", "port": 8181}],
                }])
                self.assertLessEqual(client.items(), mcp["template"]["metadata"]["labels"].items())
                hook = find_resource(resources, "Job")["spec"]["template"]["metadata"]["labels"]
                for selector in (mcp["selector"]["matchLabels"], service["selector"]):
                    self.assertTrue(
                        selector.items() - hook.items(),
                        f"Flyway pod labels {hook} unexpectedly match workload selector {selector}",
                    )

    def test_zap_denies_pod_ingress_during_staged_install(self):
        resources = self.render_policy("--set", "mcp.enabled=false")
        policy = find_resource(resources, "NetworkPolicy", component="zap-proxy")["spec"]
        self.assertIn("Ingress", policy["policyTypes"])
        self.assertEqual(policy["ingress"], [])

    def assert_ingress(self, resources, peers, port):
        policy = find_resource(resources, "NetworkPolicy", component="mcp-server")
        ingress = policy["spec"]["ingress"]
        self.assertEqual(len(ingress), 1)
        self.assertCountEqual(ingress[0]["from"], peers)
        self.assertEqual(ingress[0]["ports"], [{"protocol": "TCP", "port": port}])

    def test_no_allowed_sources_renders_empty_ingress(self):
        for peers in ([], None):
            with self.subTest(extra_ingress=peers):
                resources = self.render_policy(
                    "--set",
                    "networkPolicy.mcp.allowSameNamespace=false",
                    "--set-json",
                    "networkPolicy.mcp.extraIngress=" + json.dumps(peers),
                )
                policy = find_resource(resources, "NetworkPolicy", component="mcp-server")
                self.assertEqual(policy["spec"]["ingress"], [])
                self.assertCountEqual(policy["spec"]["policyTypes"], ["Ingress", "Egress"])

    def test_same_namespace_allows_only_configured_mcp_port(self):
        resources = self.render_policy("--set", "mcp.service.targetPort=8443")
        self.assert_ingress(resources, [{"podSelector": {}}], 8443)

    def test_explicit_peers_preserve_selectors_and_configured_port(self):
        resources = self.render_policy(
            "--set",
            "networkPolicy.mcp.allowSameNamespace=false",
            "--set",
            "mcp.service.targetPort=8443",
            "--set-json",
            "networkPolicy.mcp.extraIngress=" + json.dumps(EXPLICIT_PEERS),
        )
        self.assert_ingress(resources, EXPLICIT_PEERS, 8443)

    def test_same_namespace_and_explicit_peers_are_combined(self):
        resources = self.render_policy(
            "--set", "mcp.service.targetPort=8443",
            "--set-json",
            "networkPolicy.mcp.extraIngress=" + json.dumps(EXPLICIT_PEERS),
        )
        self.assert_ingress(resources, [{"podSelector": {}}, *EXPLICIT_PEERS], 8443)

    def test_disabled_policy_or_mcp_component_omits_policy(self):
        for setting in ("networkPolicy.mcp.enabled=false", "mcp.enabled=false"):
            with self.subTest(setting=setting):
                resources = self.render_policy("--set", setting)
                self.assertFalse(any(resource["kind"] == "NetworkPolicy" and resource["metadata"]["labels"].get(
                    "app.kubernetes.io/component") == "mcp-server" for resource in resources))


if __name__ == "__main__":
    unittest.main()
