from pathlib import Path
import json
import shutil
import subprocess
import unittest

from test_helm_security import env_values, find_resource, parse_manifests


ROOT = Path(__file__).resolve().parents[2]
CHART = ROOT / "helm" / "mcp-zap-server"
HELM = shutil.which("helm")


@unittest.skipUnless(HELM, "Helm is required")
class LaunchSafetyDeploymentTest(unittest.TestCase):
    def render(self, *arguments, error=None):
        result = subprocess.run(
            [HELM, "template", "launch-safety", str(CHART), "--values", str(CHART / "values-ci.yaml"), *arguments],
            cwd=ROOT, text=True, capture_output=True, check=False,
        )
        if error:
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(error, result.stderr)
            return None
        self.assertEqual(result.returncode, 0, result.stderr)
        return parse_manifests(result.stdout)

    def mcp(self, resources):
        return find_resource(resources, "Deployment", name="launch-safety-mcp-zap-server-mcp")

    def job_claims(self, resources):
        return [r for r in resources if r.get("kind") == "PersistentVolumeClaim"
                and r["metadata"]["name"].endswith("-mcp-data")]

    def test_sqlite_has_private_persistent_mcp_only_state_and_recreate(self):
        resources = self.render()
        mcp = self.mcp(resources)
        self.assertEqual(mcp["spec"]["strategy"], {"type": "Recreate"})
        container = mcp["spec"]["template"]["spec"]["containers"][0]
        self.assertIn("--spring.profiles.active=default,sqlite", container["args"])
        self.assertNotIn("ZAP_SCAN_RECONCILE_OPERATOR_CLIENT_IDS", env_values(container))
        self.assertEqual(env_values(container)["MCP_DATA_DIRECTORY"], "/var/lib/mcp-zap/data")
        self.assertIn({"name": "mcp-data", "mountPath": "/var/lib/mcp-zap"}, container["volumeMounts"])
        claim, = self.job_claims(resources)
        self.assertIn({"name": "mcp-data", "persistentVolumeClaim": {"claimName": claim["metadata"]["name"]}},
                      mcp["spec"]["template"]["spec"]["volumes"])
        zap = find_resource(resources, "Deployment", name="launch-safety-mcp-zap-server-zap")
        self.assertNotIn("mcp-data", [v["name"] for v in zap["spec"]["template"]["spec"].get("volumes", [])])

    def test_removed_backend_reports_how_to_upgrade(self):
        self.render("--set", "mcp.scan.jobs.store.backend=postgres", error="use mcp.profiles")
        for name in ("ZAP_SCAN_QUEUE_STORE_BACKEND", "ZAP_SCAN_JOBS_STORE_BACKEND", "SPRING_PROFILES_ACTIVE"):
            with self.subTest(name=name):
                self.render("--set-string", f"mcp.env[0].name={name}", "--set-string", "mcp.env[0].value=postgres",
                            error="set mcp.profiles")

    def test_postgres_keeps_multiworker_strategy_without_local_job_volume(self):
        resources = self.render("--set-json", 'mcp.profiles=["prod","postgres"]', *self.multi_flags())
        mcp = self.mcp(resources)
        self.assertEqual(mcp["spec"]["strategy"]["type"], "RollingUpdate")
        self.assertEqual(mcp["spec"]["replicas"], 2)
        container = mcp["spec"]["template"]["spec"]["containers"][0]
        self.assertIn("--spring.profiles.active=prod,postgres", container["args"])
        self.assertEqual(self.job_claims(resources), [])
        self.assertNotIn("MCP_DATA_DIRECTORY", env_values(container))
        self.assertNotIn("mcp-data", [v["name"] for v in mcp["spec"]["template"]["spec"].get("volumes", [])])

    def test_conflicting_database_profiles_and_malformed_lists_fail_rendering(self):
        self.render("--set-json", 'mcp.profiles=["sqlite","postgres"]', error="Choose only one database profile")
        self.render("--set-json", 'mcp.profiles=["prod,postgres"]', error="one Spring profile name")
        self.render("--set-string", "mcp.profiles=postgres", error="list of Spring profile names")

    def test_sqlite_multiple_controllers_or_autoscaling_fail_clearly(self):
        self.render(*self.multi_flags(), error="requires one MCP controller")
        self.render(*self.multi_flags(), "--set", "mcp.autoscaling.enabled=true", "--set", "mcp.autoscaling.maxReplicas=2",
                    error="requires one MCP controller")

    def test_single_controller_hpa_uses_effective_maximum_instead_of_ignored_replica_count(self):
        resources = self.render("--set", "mcp.replicaCount=3", "--set", "mcp.autoscaling.enabled=true",
                                "--set", "mcp.autoscaling.maxReplicas=1")
        deployment = self.mcp(resources)["spec"]
        self.assertNotIn("replicas", deployment)
        self.assertEqual(deployment["strategy"], {"type": "Recreate"})
        self.assertEqual(find_resource(resources, "HorizontalPodAutoscaler")["spec"]["maxReplicas"], 1)

    def test_profile_selection_is_explicit_in_the_pod_even_with_envfrom(self):
        for profiles, expected in (([], "default,sqlite"), (["prod"], "prod,sqlite"),
                                   (["sqlite"], "sqlite"), (["postgres"], "postgres")):
            with self.subTest(profiles=profiles):
                resources = self.render("--set-json", "mcp.profiles=" + json.dumps(profiles),
                                        "--set", "mcp.envFrom[0].secretRef.name=runtime")
                container = self.mcp(resources)["spec"]["template"]["spec"]["containers"][0]
                self.assertEqual(container["envFrom"], [{"secretRef": {"name": "runtime"}}])
                self.assertNotIn("SPRING_PROFILES_ACTIVE", env_values(container))
                self.assertIn("--spring.profiles.active=" + expected, container["args"])
                self.assertEqual(bool(self.job_claims(resources)), "postgres" not in profiles)

    def test_existing_private_claim_is_reused_without_publishing_a_new_one(self):
        resources = self.render("--set", "mcp.launchSafety.persistence.existingClaim=operator-private-state")
        self.assertEqual(self.job_claims(resources), [])
        volumes = self.mcp(resources)["spec"]["template"]["spec"]["volumes"]
        data = next(v for v in volumes if v["name"] == "mcp-data")
        self.assertEqual(data["persistentVolumeClaim"]["claimName"], "operator-private-state")

    def test_data_claim_cannot_alias_the_zap_workspace(self):
        self.render("--set", "mcp.launchSafety.persistence.existingClaim=shared-sensitive",
                    "--set", "zap.persistence.existingClaim=shared-sensitive", error="MCP-only claim")

    def test_private_sqlite_mount_cannot_overlap_a_shared_mount(self):
        imports = ("--set", "zap.persistence.contentImport.enabled=true",
                   "--set", "zap.persistence.workspaceSubPath=workspace",
                   "--set", "mcp.deploymentStrategy.type=Recreate")
        for setting in ("zap.persistence.mountPath", "zap.persistence.contentImport.mountPath"):
            for path in ("/var/lib", "/var/lib/mcp-zap", "/var/lib/mcp-zap/data"):
                with self.subTest(setting=setting, path=path):
                    self.render(*imports, "--set", f"{setting}={path}", error="private MCP data mount")
        self.render("--set", "zap.persistence.mountPath=/var/lib/mcp-zap-reports")
        self.render("--set", "mcp.profiles[0]=postgres", "--set", "zap.persistence.mountPath=/var/lib/mcp-zap")

    def test_chart_owned_data_directory_and_authority_cannot_be_overridden_through_extra_env(self):
        for name in ("MCP_DATA_DIRECTORY", "ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY", "ZAP_SCAN_JOBS_LAUNCHSAFETY_JOURNALDIRECTORY"):
            with self.subTest(name=name):
                self.render("--set-json", "mcp.env=" + json.dumps([{"name": name, "value": "/tmp/unsafe"}]),
                            error="chart-owned storage")

    def test_json_and_jvm_aliases_cannot_change_storage_authority_after_mount_selection(self):
        for value in ({"zap.scan.jobs.store.backend": "in-memory"},
                      {"spring": {"profiles": {"include": ["postgres"]}}},
                      {"mcp": {"data": {"directory": "/tmp/unsafe"}}}):
            with self.subTest(value=value):
                self.render("--set", "mcp.profiles[0]=postgres", "--set-json",
                            "mcp.env=" + json.dumps([{"name": "SPRING_APPLICATION_JSON", "value": json.dumps(value)}]),
                            error="launch ownership property")
        for name, value in (("JAVA_TOOL_OPTIONS", "-Dmcp.data.directory=/tmp/unsafe"),
                            ("JDK_JAVA_OPTIONS", "-Dspring.profiles.active=postgres")):
            with self.subTest(name=name):
                self.render("--set-json", "mcp.env=" + json.dumps([{"name": name, "value": value}]),
                            error="launch ownership property")

    def test_unrelated_jvm_and_bootstrap_json_remain_supported(self):
        self.render("--set-json", "mcp.env=" + json.dumps([
            {"name": "JAVA_TOOL_OPTIONS", "value": "-Xmx256m"},
            {"name": "SPRING_APPLICATION_JSON", "value": json.dumps({"zap": {"auth": {"bootstrap": {"enabled": True}}}})},
        ]))

    def multi_flags(self):
        return ("--set", "mcp.replicaCount=2", "--set", "mcp.streamableHttp.sessionAffinity.enabled=true",
                "--set", "mcp.streamableHttp.sessionAffinity.provider=service-client-ip",
                "--set", "zap.persistence.shareWithMcp=false")


if __name__ == "__main__":
    unittest.main()
