import json
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import unittest

import yaml

from test_helm_security import env_values, find_resource, parse_manifests


ROOT = Path(__file__).resolve().parents[2]
CHART = ROOT / "helm" / "mcp-zap-server"
HELM = shutil.which("helm")
RELEASE = "storage-test"
WORKSPACE = f"{RELEASE}-mcp-zap-server"
WORKSPACE_LABEL = "mcp-zap-server.io/workspace"
WORKSPACE_AFFINITY = {
    "labelSelector": {"matchLabels": {WORKSPACE_LABEL: WORKSPACE}},
    "topologyKey": "kubernetes.io/hostname",
}
COMPONENTS = (("mcp-server", "mcp-server"), ("zap-proxy", "zap"))


@unittest.skipUnless(HELM, "Helm is required for chart rendering tests")
class HelmSharedWorkspaceTest(unittest.TestCase):
    def render(self, *arguments, chart=CHART, expected_error=None):
        result = subprocess.run(
            [
                HELM,
                "template",
                RELEASE,
                str(chart),
                "--values",
                str(CHART / "values-ci.yaml"),
                *arguments,
            ],
            cwd=ROOT,
            text=True,
            capture_output=True,
            timeout=30,
        )
        if expected_error is not None:
            self.assertNotEqual(result.returncode, 0, "Invalid values unexpectedly rendered")
            self.assertIn(expected_error, result.stderr)
            return result.stderr
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def container(self, deployment, name):
        matches = [container for container in deployment["spec"]["template"]["spec"]["containers"]
                   if container["name"] == name]
        self.assertEqual(len(matches), 1)
        return matches[0]

    def assert_workspace(self, deployment, container_name, claim, mount_path):
        container = self.container(deployment, container_name)
        mounts = [mount for mount in container.get("volumeMounts", [])
                  if mount["name"] == "zap-data"]
        self.assertEqual(len(mounts), 1)
        self.assertEqual(mounts[0]["mountPath"], mount_path)
        volumes = [volume for volume in deployment["spec"]["template"]["spec"].get("volumes", [])
                   if volume["name"] == "zap-data"]
        self.assertEqual(len(volumes), 1)
        self.assertEqual(volumes[0]["persistentVolumeClaim"]["claimName"], claim)

    def test_default_shares_retained_claim_and_requires_same_workspace_node(self):
        resources = parse_manifests(self.render())
        claim = f"{RELEASE}-mcp-zap-server-zap-pvc"
        for component, container_name in COMPONENTS:
            deployment = find_resource(resources, "Deployment", component=component)
            self.assert_workspace(deployment, container_name, claim, "/zap/wrk")
            template = deployment["spec"]["template"]
            self.assertEqual(template["metadata"]["labels"][WORKSPACE_LABEL], WORKSPACE)
            self.assertEqual(template["spec"]["affinity"]["podAffinity"]
                             ["requiredDuringSchedulingIgnoredDuringExecution"], [WORKSPACE_AFFINITY])
        pvc = find_resource(resources, "PersistentVolumeClaim", name=claim)
        self.assertEqual(pvc["spec"]["accessModes"], ["ReadWriteOnce"])
        self.assertEqual(pvc["metadata"]["annotations"]["helm.sh/resource-policy"], "keep")

    def test_custom_path_updates_both_mounts_and_application_directories(self):
        resources = parse_manifests(self.render("--set", "zap.persistence.mountPath=/shared/zap/"))
        for component, container_name in COMPONENTS:
            self.assert_workspace(
                find_resource(resources, "Deployment", component=component), container_name,
                f"{RELEASE}-mcp-zap-server-zap-pvc",
                "/shared/zap/",
            )
        mcp = find_resource(resources, "Deployment", component="mcp-server")
        environment = env_values(self.container(mcp, "mcp-server"))
        self.assertEqual(environment["ZAP_REPORT_DIRECTORY"], "/shared/zap/")
        for name in ("ZAP_AUTOMATION_LOCAL_DIRECTORY", "ZAP_AUTOMATION_ZAP_DIRECTORY"):
            self.assertEqual(environment[name], "/shared/zap/automation")

    def test_workspace_subpath_initializes_both_pods_before_use(self):
        for imports in (False, True):
            with self.subTest(content_import=imports):
                settings = "zap.persistence.workspaceSubPath=workspace"
                if imports:
                    settings += ",zap.persistence.contentImport.enabled=true,mcp.deploymentStrategy.type=Recreate"
                resources = parse_manifests(self.render("--set", settings))
                for component, name in COMPONENTS:
                    deployment = find_resource(resources, "Deployment", component=component)
                    init = deployment["spec"]["template"]["spec"]["initContainers"]
                    expected = ["initialize-shared-directories"]
                    if name == "zap":
                        expected.append("install-companion-addon")
                    self.assertEqual([step["name"] for step in init], expected)
                    mounts = {m["mountPath"]: m for m in self.container(deployment, name)["volumeMounts"]
                              if m["name"] == "zap-data"}
                    self.assertEqual(mounts["/zap/wrk"]["subPath"], "workspace")
                    self.assertEqual("/zap/imports" in mounts, imports)
                    if imports:
                        self.assertEqual(mounts["/zap/imports"]["subPath"], "content-imports")
                        self.assertEqual(mounts["/zap/imports"].get("readOnly", False), name == "zap")

    def test_existing_claim_is_shared_without_creating_a_workspace_claim(self):
        resources = parse_manifests(self.render("--set", "zap.persistence.existingClaim=existing-workspace"))
        self.assertFalse(any(resource["kind"] == "PersistentVolumeClaim"
                             and resource["metadata"]["labels"].get("app.kubernetes.io/component") == "zap-proxy"
                             for resource in resources))
        for component, container_name in COMPONENTS:
            self.assert_workspace(
                find_resource(resources, "Deployment", component=component), container_name,
                "existing-workspace", "/zap/wrk"
            )

    def test_rwx_does_not_force_same_node(self):
        resources = parse_manifests(self.render("--set", "zap.persistence.accessMode=ReadWriteMany"))
        for component, container_name in COMPONENTS:
            deployment = find_resource(resources, "Deployment", component=component)
            self.assert_workspace(deployment, container_name, f"{WORKSPACE}-zap-pvc", "/zap/wrk")
            required = deployment["spec"]["template"]["spec"].get("affinity", {}).get("podAffinity", {}).get(
                "requiredDuringSchedulingIgnoredDuringExecution", [])
            self.assertNotIn(WORKSPACE_AFFINITY, required)
        self.assertEqual(find_resource(resources, "PersistentVolumeClaim", name=f"{WORKSPACE}-zap-pvc")
                         ["spec"]["accessModes"],
                         ["ReadWriteMany"])

    def test_rwo_affinity_preserves_operator_constraints(self):
        affinity = {
            "nodeAffinity": {
                "requiredDuringSchedulingIgnoredDuringExecution": {
                    "nodeSelectorTerms": [{"matchExpressions": [{
                        "key": "workload", "operator": "In", "values": ["scanner"]
                    }]}]
                }
            },
            "podAffinity": {
                "requiredDuringSchedulingIgnoredDuringExecution": [{
                    "labelSelector": {"matchLabels": {"app": "operator-helper"}},
                    "topologyKey": "topology.kubernetes.io/zone",
                }]
            },
            "podAntiAffinity": {
                "preferredDuringSchedulingIgnoredDuringExecution": [{
                    "weight": 50,
                    "podAffinityTerm": {
                        "labelSelector": {"matchLabels": {"app": "busy-workload"}},
                        "topologyKey": "kubernetes.io/hostname",
                    },
                }]
            },
        }
        resources = parse_manifests(self.render(
            "--set-json", "mcp.affinity=" + json.dumps(affinity),
            "--set-json", "zap.affinity=" + json.dumps(affinity),
        ))
        for component, _ in COMPONENTS:
            deployment = find_resource(resources, "Deployment", component=component)
            actual = deployment["spec"]["template"]["spec"]["affinity"]
            self.assertEqual(actual["nodeAffinity"], affinity["nodeAffinity"])
            self.assertEqual(actual["podAntiAffinity"], affinity["podAntiAffinity"])
            required = actual["podAffinity"]["requiredDuringSchedulingIgnoredDuringExecution"]
            expected = affinity["podAffinity"]["requiredDuringSchedulingIgnoredDuringExecution"]
            self.assertCountEqual(required, [*expected, WORKSPACE_AFFINITY])

    def test_operator_labels_cannot_replace_shared_workspace_identity(self):
        self.render(
            "--set-json", "podLabels=" + json.dumps({WORKSPACE_LABEL: "another-workspace"}),
            expected_error=f"podLabels must not override the chart-owned {WORKSPACE_LABEL} label",
        )

    def test_opt_out_keeps_zap_storage_and_removes_mcp_workspace(self):
        resources = parse_manifests(self.render("--set", "zap.persistence.shareWithMcp=false"))
        mcp = find_resource(resources, "Deployment", component="mcp-server")
        container = self.container(mcp, "mcp-server")
        self.assertFalse(any(mount["name"] == "zap-data" for mount in container.get("volumeMounts", [])))
        self.assertFalse(any(volume["name"] == "zap-data"
                             for volume in mcp["spec"]["template"]["spec"].get("volumes", [])))
        for name in ("ZAP_REPORT_DIRECTORY", "ZAP_AUTOMATION_LOCAL_DIRECTORY", "ZAP_AUTOMATION_ZAP_DIRECTORY"):
            self.assertNotIn(name, env_values(container))
        required = mcp["spec"]["template"]["spec"].get("affinity", {}).get("podAffinity", {}).get(
            "requiredDuringSchedulingIgnoredDuringExecution", [])
        self.assertNotIn(WORKSPACE_AFFINITY, required)
        zap = find_resource(resources, "Deployment", component="zap-proxy")
        self.assert_workspace(zap, "zap", f"{WORKSPACE}-zap-pvc", "/zap/wrk")
        find_resource(resources, "PersistentVolumeClaim", name=f"{WORKSPACE}-zap-pvc")

    def test_disabled_persistence_omits_all_workspace_resources(self):
        resources = parse_manifests(self.render(
            "--set", "zap.persistence.enabled=false",
            "--set", "zap.persistence.shareWithMcp=false",
        ))
        self.assertFalse(any(resource["kind"] == "PersistentVolumeClaim"
                             and resource["metadata"]["labels"].get("app.kubernetes.io/component") == "zap-proxy"
                             for resource in resources))
        for component, container_name in COMPONENTS:
            deployment = find_resource(resources, "Deployment", component=component)
            self.assertFalse(any(mount["name"] == "zap-data"
                                 for mount in self.container(deployment, container_name).get("volumeMounts", [])))
            self.assertFalse(any(volume["name"] == "zap-data"
                                 for volume in deployment["spec"]["template"]["spec"].get("volumes", [])))

    def test_claim_retention_can_be_disabled(self):
        resources = parse_manifests(self.render("--set", "zap.persistence.retainOnDelete=false"))
        pvc = find_resource(resources, "PersistentVolumeClaim", name=f"{WORKSPACE}-zap-pvc")
        self.assertNotIn("helm.sh/resource-policy", pvc["metadata"].get("annotations", {}))

    def test_zap_only_deployment_keeps_its_workspace(self):
        resources = parse_manifests(self.render("--set", "mcp.enabled=false"))
        self.assertFalse(any(resource["kind"] == "Deployment"
                             and resource["metadata"]["labels"].get("app.kubernetes.io/component") == "mcp-server"
                             for resource in resources))
        zap = find_resource(resources, "Deployment", component="zap-proxy")
        self.assert_workspace(zap, "zap", f"{WORKSPACE}-zap-pvc", "/zap/wrk")
        # The companion installer still runs with the MCP deployment disabled.
        self.render("--set", "mcp.enabled=false,mcp.image.tag=v0.19.0",
                    expected_error="mcp.image.tag")

    def test_source_image_overrides_both_application_containers(self):
        resources = parse_manifests(self.render("--set",
            "mcp.image.repository=mcp-zap-server,mcp.image.tag=dev,mcp.image.pullPolicy=Never"))
        zap = find_resource(resources, "Deployment", component="zap-proxy")
        installer = next(c for c in zap["spec"]["template"]["spec"]["initContainers"]
                         if c["name"] == "install-companion-addon")
        mcp = self.container(find_resource(resources, "Deployment", component="mcp-server"), "mcp-server")
        for container in (installer, mcp):
            self.assertEqual(container["image"], "mcp-zap-server:dev")
            self.assertEqual(container["imagePullPolicy"], "Never")

    def test_zap_home_pvc_and_retained_reports_wire_cleanly(self):
        resources = parse_manifests(self.render(
            "--set", "zap.persistence.home.enabled=true",
            "--set", "mcp.reports.retainedEnabled=true",
        ))
        home_pvc = find_resource(resources, "PersistentVolumeClaim", name=f"{WORKSPACE}-zap-home-pvc")
        self.assertEqual(home_pvc["spec"]["accessModes"], ["ReadWriteOnce"])
        self.assertEqual(home_pvc["metadata"]["annotations"]["helm.sh/resource-policy"], "keep")
        zap = find_resource(resources, "Deployment", component="zap-proxy")
        zap_container = self.container(zap, "zap")
        self.assertEqual(env_values(zap_container)["ZAP_REPORT_DIRECTORY"], "/zap/wrk")
        pod_uid = next(e for e in zap_container["env"] if e["name"] == "MCPZAP_POD_UID")
        self.assertEqual(pod_uid["valueFrom"]["fieldRef"]["fieldPath"], "metadata.uid")
        self.assertIn({"name": "zap-boot", "mountPath": "/run/mcpzap"}, zap_container["volumeMounts"])
        home_mounts = [m for m in zap_container["volumeMounts"] if m["name"] == "zap-home"]
        self.assertEqual(home_mounts, [{"name": "zap-home", "mountPath": "/home/zap/.ZAP"}])
        mcp = find_resource(resources, "Deployment", component="mcp-server")
        mcp_container = self.container(mcp, "mcp-server")
        self.assertEqual(env_values(mcp_container)["ZAP_REPORT_RETAINED_ENABLED"], "true")
        self.assertFalse(any(m["name"] == "zap-home" for m in mcp_container.get("volumeMounts", [])))

    def test_postgres_reports_do_not_require_a_shared_workspace_or_mcp_writer_credentials(self):
        for preset in ("values-ci.yaml", "values-ha.yaml"):
            with self.subTest(preset=preset):
                resources = parse_manifests(self.render(
                    "--values", str(CHART / preset), "--set", "zap.persistence.shareWithMcp=false",
                ))
                mcp = find_resource(resources, "Deployment", component="mcp-server")
                mcp_env = env_values(self.container(mcp, "mcp-server"))
                self.assertEqual(mcp_env["ZAP_REPORT_AUTO_SAVE"], "auto")
                self.assertEqual(mcp_env["ZAP_REPORT_RETENTION_DAYS"], "")
                self.assertEqual(mcp_env["ZAP_REPORT_STORAGE_BUDGET_MIB"], "")
                self.assertNotIn("ZAP_REPORT_DIRECTORY", mcp_env)
                self.assertNotIn("mcp-zap-observer", json.dumps(mcp))
                zap = find_resource(resources, "Deployment", component="zap-proxy")
                installer = next(c for c in zap["spec"]["template"]["spec"]["initContainers"]
                                 if c["name"] == "install-companion-addon")
                self.assertEqual(installer["args"], ["--install-companion", "--zap-home", "/home/zap/.ZAP"])
                self.assertEqual(installer["image"], self.container(mcp, "mcp-server")["image"])
                version = json.loads((ROOT / ".mcp/server.json").read_text())["version"]
                self.assertTrue(installer["image"].endswith(f":v{version}"), installer["image"])
                zap_env = env_values(self.container(zap, "zap"))
                prefix = "MCPZAP_OBSERVATION_POSTGRES_"
                for suffix in ("USERNAME", "PASSWORD"):
                    self.assertEqual(zap_env[prefix + suffix], {
                        "secretKeyRef": {"name": "mcp-zap-observer", "key": prefix + suffix}})
                if preset == "values-ha.yaml":
                    self.assertEqual(zap_env[prefix + "URL"], mcp_env["ZAP_SCAN_JOBS_STORE_POSTGRES_URL"])
                    self.assertNotIn("mcp-zap-rds", json.dumps(zap))
                    self.assertNotIn("mcp-zap-rds", json.dumps(find_resource(resources, "Job")))
                else:
                    self.assertEqual(zap_env[prefix + "URL"], {
                        "secretKeyRef": {"name": "mcp-zap-observer", "key": prefix + "URL"}})

    def test_policy_overrides_preserve_false_and_allow_explicit_writer_endpoint(self):
        url = "jdbc:postgresql://jobs:5432/db?sslmode=verify-full"
        resources = parse_manifests(self.render(
            "--is-upgrade", "--set", "mcp.reports.autoSave=false",
            "--set", "mcp.reports.retentionDays=14,mcp.reports.storageBudgetMiB=256",
            "--set-string", "zap.observations.postgres.url=" + url,
            "--set", "zap.observations.postgres.existingSecret.name=instance-one",
        ))
        mcp = find_resource(resources, "Deployment", component="mcp-server")
        policy = env_values(self.container(mcp, "mcp-server"))
        self.assertEqual(policy["ZAP_REPORT_AUTO_SAVE"], "false")
        self.assertEqual(policy["ZAP_REPORT_RETENTION_DAYS"], "14")
        self.assertEqual(policy["ZAP_REPORT_STORAGE_BUDGET_MIB"], "256")
        zap = find_resource(resources, "Deployment", component="zap-proxy")
        writer = env_values(self.container(zap, "zap"))
        self.assertEqual(writer["MCPZAP_OBSERVATION_POSTGRES_URL"], url)
        self.assertEqual(writer["MCPZAP_OBSERVATION_POSTGRES_PASSWORD"]["secretKeyRef"]["name"], "instance-one")

    def test_external_engine_needs_no_chart_managed_home_or_writer(self):
        resources = parse_manifests(self.render(
            "--set", "zap.enabled=false,zap.persistence.shareWithMcp=false",
            "--set", "mcp.zapClient.url=external-zap,mcp.reports.autoSave=true",
        ))
        mcp = find_resource(resources, "Deployment", component="mcp-server")
        self.assertEqual(env_values(self.container(mcp, "mcp-server"))["ZAP_REPORT_AUTO_SAVE"], "true")
        self.assertNotIn("mcp-zap-observer", json.dumps(resources))
        self.assertFalse(any(item["kind"] == "PersistentVolumeClaim" for item in resources))

    def test_writer_never_inherits_runtime_credentials_from_jobs_url(self):
        for source in ({"value": "jdbc:postgresql://jobs/db?user=runtime"},
                       {"valueFrom": {"secretKeyRef": {"name": "runtime-db", "key": "jdbc"}}}):
            with self.subTest(source=source):
                resources = parse_manifests(self.render(
                    "--set-json", "mcp.env=" + json.dumps([{"name": "ZAP_SCAN_JOBS_STORE_POSTGRES_URL", **source}]),
                ))
                zap = find_resource(resources, "Deployment", component="zap-proxy")
                url = env_values(self.container(zap, "zap"))["MCPZAP_OBSERVATION_POSTGRES_URL"]
                self.assertEqual(url, {"secretKeyRef": {
                    "name": "mcp-zap-observer", "key": "MCPZAP_OBSERVATION_POSTGRES_URL"}})

    def test_managed_zap_requires_its_own_writer(self):
        for setting, detail in (
            ("zap.persistence.home.enabled=false", "zap.persistence.home.enabled"),
            ("zap.companionAddon.enabled=false", "zap.companionAddon.enabled"),
            ("zap.observations.enabled=false", "zap.observations.enabled"),
            ("zap.observations.postgres.existingSecret.name=", "existingSecret.name"),
            ("migrations.postgres.existingSecret.name=mcp-zap-observer", "dedicated"),
            ("mcp.security.existingSecret.name=mcp-zap-observer", "dedicated"),
            ("mcp.envFrom[0].secretRef.name=mcp-zap-observer", "dedicated"),
            ("mcp.env[0].name=ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD,"
             "mcp.env[0].valueFrom.secretKeyRef.name=mcp-zap-observer", "dedicated"),
            ("zap.observations.postgres.url=jdbc:postgresql://jobs/db?user=runtime", "credentials"),
            ("zap.observations.postgres.url=jdbc:postgresql://jobs/other,"
             "mcp.env[0].name=ZAP_SCAN_JOBS_STORE_POSTGRES_URL,"
             "mcp.env[0].value=jdbc:postgresql://jobs/db", "same PostgreSQL URL"),
        ):
            with self.subTest(setting=setting):
                self.render("--set", setting, expected_error=detail)

    def test_report_policy_rejects_invalid_values_and_setting_overrides(self):
        for setting, detail in (
            ("mcp.reports=false", "mcp.reports.autoSave=false"),
            ("mcp.reports.autoSave=yes", "mcp.reports.autoSave"),
            ("mcp.reports.retentionDays=36501", "mcp.reports.retentionDays"),
            ("mcp.reports.storageBudgetMiB=0", "mcp.reports.storageBudgetMiB"),
            ("mcp.reports.storageBudgetMiB=8796093022208", "mcp.reports.storageBudgetMiB"),
            ("mcp.env[0].name=ZAP_REPORT_AUTO_SAVE,mcp.env[0].value=true", "mcp.reports"),
            ("mcp.env[0].name=JAVA_TOOL_OPTIONS,mcp.env[0].value=-Dzap.report.retention-days=1", "mcp.reports"),
        ):
            with self.subTest(setting=setting):
                self.render("--set", setting, expected_error=detail)
        self.render("--set-json", "mcp.env=" + json.dumps([{
            "name": "SPRING_APPLICATION_JSON", "value": '{"zap":{"report":{"storage-budget-mib":"42"}}}'
        }]), expected_error="mcp.reports")

    def test_reused_values_without_home_and_reports_maps(self):
        with tempfile.TemporaryDirectory() as directory:
            chart = Path(directory) / "chart"
            shutil.copytree(CHART, chart)
            values_path = chart / "values.yaml"
            values = yaml.safe_load(values_path.read_text(encoding="utf-8"))
            del values["zap"]["persistence"]["home"]
            del values["mcp"]["reports"]
            values_path.write_text(yaml.safe_dump(values), encoding="utf-8")
            for overrides in ([], ["--set", "zap.persistence.home.enabled=true",
                                  "--set", "mcp.reports.retainedEnabled=true"]):
                with self.subTest(overrides=overrides):
                    # Match Helm --reuse-values: the release's old defaults replace the new defaults.
                    upgraded = parse_manifests(self.render("--is-upgrade", *overrides, chart=chart))
                    current = parse_manifests(self.render("--is-upgrade", *overrides))
                    self.assertEqual(upgraded, current)
                    home_claims = [pvc for pvc in upgraded if pvc["kind"] == "PersistentVolumeClaim"
                                   and pvc["metadata"]["name"] == f"{WORKSPACE}-zap-home-pvc"]
                    self.assertEqual(len(home_claims), 1)
            del values["zap"]["companionAddon"]
            del values["zap"]["observations"]
            values_path.write_text(yaml.safe_dump(values), encoding="utf-8")
            self.render("--is-upgrade", chart=chart, expected_error="Managed ZAP requires")

    def test_legacy_reports_switch_on_upgrade(self):
        self.render("--is-upgrade", "--set", "zap.reports.retainedEnabled=true",
                    expected_error="Use mcp.reports.retainedEnabled")
        resources = parse_manifests(self.render(
            "--is-upgrade", "--set", "zap.reports.retainedEnabled=true,mcp.reports.retainedEnabled=true",
        ))
        mcp = find_resource(resources, "Deployment", component="mcp-server")
        self.assertEqual(env_values(self.container(mcp, "mcp-server"))["ZAP_REPORT_RETAINED_ENABLED"], "true")

    def test_custom_home_matches_zap_command_and_mount(self):
        resources = parse_manifests(self.render(
            "--set", "zap.persistence.home.enabled=true",
            "--set", "zap.persistence.home.mountPath=/private/zap-home",
            "--set", "zap.persistence.home.existingClaim=private-home",
        ))
        pod = find_resource(resources, "Deployment", component="zap-proxy")["spec"]["template"]["spec"]
        zap = pod["containers"][0]
        home = next(m for m in zap["volumeMounts"] if m["name"] == "zap-home")
        self.assertEqual(home["mountPath"], "/private/zap-home")
        self.assertEqual(zap["command"][:2], ["/bin/sh", "-ec"])
        argv = shlex.split(zap["command"][2])
        self.assertEqual(argv.count("-dir"), 1)
        self.assertEqual(argv[argv.index("-dir") + 1], home["mountPath"])
        volume = next(v for v in pod["volumes"] if v["name"] == home["name"])
        self.assertEqual(volume["persistentVolumeClaim"]["claimName"], "private-home")

    def test_private_home_rejects_existing_and_generated_claim_aliases(self):
        for key, generated, detail in (
            ("zap.persistence.existingClaim", f"{WORKSPACE}-zap-pvc", "workspace claim"),
        ):
            for settings in (
                [f"{key}=common", "zap.persistence.home.existingClaim=common"],
                [f"zap.persistence.home.existingClaim={generated}"],
                [f"{key}={WORKSPACE}-zap-home-pvc"],
            ):
                with self.subTest(settings=settings):
                    self.render("--set", "zap.persistence.home.enabled=true",
                                "--set", ",".join(settings), expected_error=detail)

    def test_home_ignores_unused_claim_names(self):
        # The workspace claim is unused when persistence is disabled.
        resources = parse_manifests(self.render(
            "--set", "zap.persistence.home.enabled=true,zap.persistence.home.existingClaim=private-home",
            "--set", "zap.persistence.enabled=false,zap.persistence.shareWithMcp=false",
            "--set", "zap.persistence.existingClaim=private-home",
            "--set", "mcp.profiles[0]=postgres",
        ))
        pod = find_resource(resources, "Deployment", component="zap-proxy")["spec"]["template"]["spec"]
        self.assertEqual(pod["volumes"], [
            {"name": "zap-boot", "emptyDir": {"sizeLimit": "1Mi"}},
            {"name": "zap-home", "persistentVolumeClaim": {"claimName": "private-home"}},
        ])

    def test_zap_home_and_retained_reports_reject_unsafe_configs(self):
        self.render(
            "--set", "zap.persistence.home.enabled=true",
            "--set", "zap.persistence.home.accessMode=ReadWriteMany",
            expected_error="private to one ZAP instance",
        )
        self.render(
            "--set", "zap.persistence.home.enabled=true",
            "--set", "zap.persistence.home.mountPath=/zap/wrk/home",
            expected_error="must not overlap zap.persistence.mountPath",
        )
        self.render(
            "--set", "zap.persistence.home.enabled=true",
            "--set-json", 'zap.config.extraArgs=["-dir","/elsewhere"]',
            expected_error="Set the ZAP home directory with zap.persistence.home.mountPath",
        )
        self.render(
            "--set", "zap.persistence.shareWithMcp=false",
            "--set", "mcp.reports.retainedEnabled=true",
            expected_error="requires chart-managed MCP and ZAP",
        )


if __name__ == "__main__":
    unittest.main()
