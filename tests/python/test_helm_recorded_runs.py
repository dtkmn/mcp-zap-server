import json
import subprocess
import unittest

from test_helm_security import CHART, HELM, ROOT, env_values, find_resource, parse_manifests


RELEASE = "records-test"
CLAIM = "published-records"
MOUNT = "/var/run/mcp-zap-observations"
DIRECTORY = "ZAP_OBSERVATIONS_DIRECTORY"


@unittest.skipUnless(HELM, "Helm is required for chart rendering tests")
class RecordedRunsChartTest(unittest.TestCase):
    def render(self, *settings, claim=CLAIM, preset="values-ci.yaml", env=None, error=None):
        args = [HELM, "template", RELEASE, str(CHART), "-f", str(CHART / preset)]
        if claim is not None:
            args.extend(["--set", f"mcp.recordedRuns.existingClaim={claim}"])
        for setting in settings:
            args.extend(["--set", setting])
        if env:
            args.extend(["--set-json", "mcp.env=" + json.dumps([env])])
        result = subprocess.run(args, cwd=ROOT, text=True, capture_output=True, timeout=30)
        if error:
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(error, result.stderr)
            return
        self.assertEqual(result.returncode, 0, result.stderr)
        return parse_manifests(result.stdout)

    def test_defaults_leave_the_directory_and_volume_unconfigured(self):
        resources = self.render(claim=None)
        self.assertNotIn(DIRECTORY, str(resources))
        self.assertNotIn(MOUNT, str(resources))
        self.assertNotIn("mcp-recorded-runs", str(resources))
        # Earlier chart versions have no recordedRuns key when reusing values.
        self.assertEqual(self.render("mcp.recordedRuns=null", claim=None), resources)

    def test_existing_claim_is_read_only_and_exclusive_to_mcp_including_ha(self):
        for preset in ("values-ci.yaml", "values-ha.yaml"):
            with self.subTest(preset=preset):
                resources = self.render(preset=preset)
                mcp = find_resource(resources, "Deployment", component="mcp-server")
                pod = mcp["spec"]["template"]["spec"]
                container = next(c for c in pod["containers"] if c["name"] == "mcp-server")
                self.assertEqual(env_values(container)[DIRECTORY], MOUNT)
                mounts = [m for m in container["volumeMounts"] if m["mountPath"] == MOUNT]
                self.assertEqual(mounts, [{"name": "mcp-recorded-runs", "mountPath": MOUNT, "readOnly": True}])
                volumes = [v for v in pod["volumes"] if v["name"] == mounts[0]["name"]]
                self.assertEqual([v["persistentVolumeClaim"] for v in volumes],
                                 [{"claimName": CLAIM, "readOnly": True}])
                self.assertNotIn("mcp-recorded-runs", str(pod.get("initContainers", [])))
                for resource in resources:
                    if resource is not mcp:
                        self.assertNotIn(CLAIM, str(resource))
                        self.assertNotIn(MOUNT, str(resource))
                        self.assertNotIn(DIRECTORY, str(resource))

    def test_records_can_be_the_only_mcp_volume(self):
        resources = self.render("mcp.profiles[0]=postgres", "zap.persistence.shareWithMcp=false")
        pod = find_resource(resources, "Deployment", component="mcp-server")["spec"]["template"]["spec"]
        self.assertEqual([v["name"] for v in pod["volumes"]], ["mcp-recorded-runs"])
        self.assertEqual([m["mountPath"] for m in pod["containers"][0]["volumeMounts"]], [MOUNT])

    def test_rejects_aliases_of_writable_claims(self):
        for key, suffix in (("zap.persistence", "zap-pvc"), ("zap.persistence.home", "zap-home-pvc"),
                            ("mcp.launchSafety.persistence", "mcp-data")):
            with self.subTest(key=key):
                home = "zap.persistence.home.enabled=true"
                self.render(home, f"{key}.existingClaim={CLAIM}", error="must be separate")
                self.render(home, claim=f"{RELEASE}-mcp-zap-server-{suffix}", error="must be separate")
        self.render("zap.extraVolumes[0].name=extra",
                    f"zap.extraVolumes[0].persistentVolumeClaim.claimName={CLAIM}",
                    error="must not be shared with zap.extraVolumes")

    def test_rejects_overlapping_directories_but_allows_a_sibling(self):
        for settings in (
            (f"zap.persistence.mountPath={MOUNT}",),
            ("zap.persistence.mountPath=/var/run/",),
            ("zap.persistence.mountPath=/run/mcp-zap-observations/files",),
            ("zap.persistence.home.enabled=true", f"zap.persistence.home.mountPath={MOUNT}/home"),
            ("zap.persistence.contentImport.enabled=true", "zap.persistence.workspaceSubPath=workspace",
             "mcp.deploymentStrategy.type=Recreate", f"zap.persistence.contentImport.mountPath={MOUNT}"),
        ):
            with self.subTest(settings=settings):
                self.render(*settings, error="must not overlap storage path")
        self.render(f"zap.persistence.mountPath={MOUNT}-sibling")

    def test_rejects_invalid_claims_and_configured_claim_without_mcp(self):
        for claim in ("false", "bad/name", ".hidden", "a" * 254):
            with self.subTest(claim=claim):
                self.render(claim=claim, error="must be empty or a valid PVC name")
        self.render("mcp.enabled=false", error="requires mcp.enabled=true")

    def test_chart_owns_directory_including_when_disabled(self):
        for name, value in (
            (DIRECTORY, "/other"),
            ("JAVA_TOOL_OPTIONS", "-Dzap.observations.directory=/other"),
            ("SPRING_APPLICATION_JSON", json.dumps({"zap": {"observations": {"directory": "/other"}}})),
        ):
            for claim in (None, CLAIM):
                with self.subTest(name=name, claim=claim):
                    self.render(claim=claim, env={"name": name, "value": value},
                                error="must not override the recorded runs directory")
