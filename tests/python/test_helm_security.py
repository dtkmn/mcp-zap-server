import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

import yaml


ROOT = Path(__file__).resolve().parents[2]
CHART = ROOT / "helm" / "mcp-zap-server"
HELM = shutil.which("helm")


def parse_manifests(rendered):
    return [resource for resource in yaml.safe_load_all(rendered) if resource is not None]


def find_resource(resources, kind, component=None, name=None):
    matches = [resource for resource in resources
               if resource["kind"] == kind
               and (component is None or resource.get("metadata", {}).get("labels", {}).get(
                   "app.kubernetes.io/component") == component)
               and (name is None or resource.get("metadata", {}).get("name") == name)]
    if len(matches) != 1:
        raise AssertionError(f"Expected one {kind} resource for component={component}, name={name}; got {len(matches)}")
    return matches[0]


def env_values(container):
    return {entry["name"]: entry["value"] if "value" in entry else entry["valueFrom"]
            for entry in container.get("env", [])}


@unittest.skipUnless(HELM, "Helm is required for chart rendering tests")
class HelmSecurityTest(unittest.TestCase):
    def render(self, *arguments, preset="values-ci.yaml", succeeds=True, chart=CHART):
        result = subprocess.run(
            [HELM, "template", "security-test", str(chart), "--values", str(chart / preset), *arguments],
            cwd=ROOT, text=True, capture_output=True, timeout=30,
        )
        if succeeds:
            self.assertEqual(result.returncode, 0, result.stderr)
            return parse_manifests(result.stdout)
        self.assertNotEqual(result.returncode, 0, "Unsafe configuration unexpectedly rendered")
        return result.stderr

    def multi(self, *arguments, succeeds=True):
        return self.render(
            "--set", "mcp.profiles[0]=postgres",
            "--set", "mcp.replicaCount=2",
            "--set", "mcp.streamableHttp.sessionAffinity.enabled=true",
            "--set", "mcp.streamableHttp.sessionAffinity.provider=service-client-ip",
            "--set", "zap.persistence.shareWithMcp=false",
            "--set", "mcp.security.jwt.enabled=true",
            "--set-string", "mcp.security.jwt.secret=ci-only-jwt-signing-key-not-for-production",
            *arguments, succeeds=succeeds,
        )

    def mcp_container(self, resources):
        deployment = find_resource(resources, "Deployment", component="mcp-server")
        return next(container for container in deployment["spec"]["template"]["spec"]["containers"]
                    if container["name"] == "mcp-server")

    def assert_single_internal_replica(self, resources):
        deployment = find_resource(resources, "Deployment", component="mcp-server")
        self.assertEqual(deployment["spec"]["replicas"], 1)
        service = find_resource(resources, "Service", component="mcp-server")
        self.assertEqual(service["spec"]["type"], "ClusterIP")
        self.assertFalse(any(resource["kind"] == "HorizontalPodAutoscaler" for resource in resources))

    def assert_default_probes(self, container):
        self.assertEqual(container["livenessProbe"]["tcpSocket"], {"port": 7456})
        self.assertNotIn("startupProbe", container)
        self.assertEqual(container["readinessProbe"]["httpGet"], {"path": "/actuator/health/readiness", "port": 7456})

    def test_shipped_presets_use_single_mcp_replica_and_internal_service(self):
        for preset in ("values-aws.yaml", "values-gcp.yaml", "values-secure-existing-secret.yaml"):
            with self.subTest(preset=preset):
                self.assert_single_internal_replica(self.render(preset=preset))

    def test_default_replica_probes_and_address_guards(self):
        resources = self.render(preset="values-ci.yaml")
        with self.subTest(check="replica and service"):
            self.assert_single_internal_replica(resources)
        container = self.mcp_container(resources)
        with self.subTest(check="probes"):
            self.assert_default_probes(container)
        with self.subTest(check="address guards"):
            environment = env_values(container)
            self.assertEqual(environment["ZAP_URL_BLACKLIST"], "")
            self.assertEqual(environment["ZAP_ALLOW_LOCALHOST"], "false")
            self.assertEqual(environment["ZAP_ALLOW_PRIVATE_NETWORKS"], "false")

    def test_http_crawl_limits_render_independently(self):
        for args, depth, children in (
            ((), "10", "1000"),
            (("--set", "mcp.scan.limits.spiderMaxChildren=10"), "10", "10"),
            (("--set", "mcp.scan.limits.spiderMaxDepth=2,mcp.scan.limits.spiderMaxChildren=0"), "2", "0"),
        ):
            with self.subTest(args=args):
                env = env_values(self.mcp_container(self.render(*args)))
                self.assertEqual(env["ZAP_SPIDER_MAX_DEPTH"], depth)
                self.assertEqual(env["ZAP_SPIDER_MAX_CHILDREN"], children)

    def test_explicit_target_denies_survive_rendering_with_local_and_private_opt_ins(self):
        rules = "localhost,127.0.0.1,10.0.0.0/8,::1/128,*.blocked.invalid"
        resources = self.render(
            "--set-json", "mcp.scan.url.blacklist=" + json.dumps(rules),
            "--set", "mcp.scan.url.allowLocalhost=true",
            "--set", "mcp.scan.url.allowPrivateNetworks=true",
            "--set-string", "mcp.scan.url.whitelist=*",
        )
        environment = env_values(self.mcp_container(resources))
        self.assertEqual(environment["ZAP_URL_BLACKLIST"], rules)
        self.assertEqual(environment["ZAP_ALLOW_LOCALHOST"], "true")
        self.assertEqual(environment["ZAP_ALLOW_PRIVATE_NETWORKS"], "true")
        self.assertEqual(environment["ZAP_URL_WHITELIST"], "*")

    def test_ha_emits_shared_revocation_tls_and_stable_affinity(self):
        resources = self.render(preset="values-ha.yaml")
        container = self.mcp_container(resources)
        with self.subTest(check="probes"):
            self.assert_default_probes(container)
        environment = env_values(container)
        self.assertEqual(environment["JWT_REVOCATION_STORE_BACKEND"], "postgres")
        self.assertEqual(environment["JWT_REVOCATION_STORE_POSTGRES_PASSWORD"], {
            "secretKeyRef": {"name": "mcp-zap-rds", "key": "RDS_PASSWORD"}})
        ingress = find_resource(resources, "Ingress", component="mcp-server")
        self.assertEqual(ingress["spec"]["tls"], [{
            "secretName": "mcp-zap-tls", "hosts": ["mcp-zap.example.com"]}])
        annotations = ingress["metadata"]["annotations"]
        self.assertEqual(annotations["nginx.ingress.kubernetes.io/ssl-redirect"], "true")
        self.assertEqual(annotations["nginx.ingress.kubernetes.io/upstream-hash-by"],
                         "$remote_addr$http_user_agent")

    def test_hpa_maximum_requires_affinity(self):
        error = self.render("--set", "mcp.autoscaling.enabled=true", "--set", "mcp.autoscaling.minReplicas=1", "--set", "mcp.autoscaling.maxReplicas=3", succeeds=False)
        self.assertIn("requires mcp.streamableHttp.sessionAffinity.enabled", error)

    def test_multi_jwt_rejects_local_state_even_outside_jwt_mode(self):
        for mode in ("api-key", "jwt", "none"):
            with self.subTest(mode=mode):
                self.assertIn("multi-replica JWT requires", self.multi("--set", "mcp.security.mode=" + mode, succeeds=False))

    def test_multi_jwt_accepts_explicit_postgres_url_only_configuration(self):
        resources = self.multi("--set", "mcp.security.jwt.revocation.backend=postgres", "--set-string", "mcp.security.jwt.revocation.postgres.url=jdbc:postgresql://database/test")
        environment = env_values(self.mcp_container(resources))
        self.assertEqual(environment["JWT_REVOCATION_STORE_BACKEND"], "postgres")
        self.assertEqual(environment["JWT_REVOCATION_STORE_POSTGRES_URL"], "jdbc:postgresql://database/test")

    def test_postgres_requires_url(self):
        error = self.multi("--set", "mcp.security.jwt.revocation.backend=postgres", succeeds=False)
        self.assertIn("postgres.url is required", error)

    def test_explicit_security_env_and_spring_aliases_cannot_bypass_values(self):
        for name in ("JWT_ENABLED", "JWT_REVOCATION_STORE_BACKEND", "JWT_REVOCATION_STORE_POSTGRES_URL", "MCP_SECURITY_MODE", "MCP_SERVER_AUTH_JWT_REVOCATION_BACKEND", "MCP_SERVER_SECURITY_ENABLED", "mcp.server.auth.jwt.revocation.backend"):
            with self.subTest(name=name):
                error = self.render("--set-json", "mcp.env=" + json.dumps([{"name": name, "value": "in-memory"}]), succeeds=False)
                self.assertIn("must not override chart-owned security", error)

    def test_spring_json_rejects_nested_dotted_and_relaxed_security_keys(self):
        for value in ({"mcp": {"server": {"auth": {"jwt": {"revocation": {"backend": "in-memory"}}}}}}, {"mcp.server.auth.jwt.revocation.backend": "in-memory"}, {"mcp": {"server": {"security": {"enabled": False}}}}, {"mcp_server_auth_jwt_enabled": True}, {"JWT_REVOCATION_STORE_BACKEND": "in-memory"}, {"JWT_ENABLED": True}):
            with self.subTest(value=value):
                env = [{"name": "SPRING_APPLICATION_JSON", "value": json.dumps(value)}]
                error = self.render("--set-json", "mcp.env=" + json.dumps(env), succeeds=False)
                self.assertIn("SPRING_APPLICATION_JSON must not override", error)

    def test_spring_json_preserves_bootstrap_profiles_and_custom_client_configuration(self):
        value = {"mcp": {"server": {"auth": {"bootstrap": {"profiles": []}, "apiKeys": [{"clientId": "test-client", "key": "ci-only-test-key"}]}}}}
        resources = self.render("--set-json", "mcp.env=" + json.dumps([{"name": "SPRING_APPLICATION_JSON", "value": json.dumps(value)}]))
        environment = env_values(self.mcp_container(resources))
        self.assertEqual(json.loads(environment["SPRING_APPLICATION_JSON"]), value)

    def test_malformed_or_non_object_json_is_rejected(self):
        for value in ("{broken", "[]", "null"):
            with self.subTest(value=value):
                self.render("--set-json", "mcp.env=" + json.dumps([{"name": "SPRING_APPLICATION_JSON", "value": value}]), succeeds=False)

    def test_jvm_property_overrides_cannot_bypass_chart_controls(self):
        for name in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
            for property_name in ("mcp.server.auth.jwt.revocation.backend", "JWT_REVOCATION_STORE_BACKEND", '"mcp.server.auth.jwt.enabled', "spring.application.json", "zap.report.directory", "ZAP_AUTOMATION_LOCAL_DIRECTORY"):
                with self.subTest(name=name, property_name=property_name):
                    env = [{"name": name, "value": "-D" + property_name + "=in-memory"}]
                    self.render("--set-json", "mcp.env=" + json.dumps(env), succeeds=False)
            env = [{"name": name, "value": "-Xmx512m -XX:+UseG1GC -Duser.timezone=UTC"}]
            self.render("--set-json", "mcp.env=" + json.dumps(env))

    def test_shared_workspace_cannot_be_silently_overridden(self):
        for name in ("ZAP_REPORT_DIRECTORY", "ZAP_AUTOMATION_LOCAL_DIRECTORY", "ZAP_AUTOMATION_ZAP_DIRECTORY"):
            with self.subTest(name=name):
                error = self.render("--set-json", "mcp.env=" + json.dumps([{"name": name, "value": "/different"}]), succeeds=False)
                self.assertIn("must not override shared workspace", error)
                env = [{"name": "SPRING_APPLICATION_JSON", "value": json.dumps({name: "/different"})}]
                error = self.render("--set-json", "mcp.env=" + json.dumps(env), succeeds=False)
                self.assertIn("must not override shared workspace", error)

    def test_shared_workspace_rejects_rwop_and_multi_replica_rwo(self):
        for arguments in (("zap.persistence.accessMode=ReadWriteOncePod",), ("mcp.replicaCount=2", "mcp.streamableHttp.sessionAffinity.enabled=true", "mcp.streamableHttp.sessionAffinity.provider=service-client-ip")):
            with self.subTest(arguments=arguments):
                self.render(*[part for argument in arguments for part in ("--set", argument)], succeeds=False)

    def test_affinity_provider_requires_its_exposure_route(self):
        for provider, expected in (("ingress-nginx", "ingress.enabled=true"), ("aws-nlb", "service.type=LoadBalancer")):
            with self.subTest(provider=provider):
                error = self.render("--set", "mcp.replicaCount=2", "--set", "zap.persistence.shareWithMcp=false", "--set", "mcp.streamableHttp.sessionAffinity.enabled=true", "--set", "mcp.streamableHttp.sessionAffinity.provider=" + provider, succeeds=False)
                self.assertIn(expected, error)

    def test_ingress_requires_tls(self):
        self.assertIn("MCP ingress requires TLS", self.render("--set", "mcp.ingress.enabled=true", succeeds=False))

    def test_nginx_cannot_disable_https_or_hash_on_new_session_id(self):
        for annotation, value in (("nginx.ingress.kubernetes.io/ssl-redirect", "false"), ("nginx.ingress.kubernetes.io/upstream-hash-by", "$http_mcp_session_id")):
            with self.subTest(annotation=annotation):
                self.render("--set-json", "mcp.ingress.annotations=" + json.dumps({annotation: value}), preset="values-ha.yaml", succeeds=False)

    def test_aws_tls_listener_cannot_claim_multi_replica_source_ip_affinity(self):
        error = self.render("--set", "mcp.replicaCount=2", "--set", "zap.persistence.shareWithMcp=false", "--set", "mcp.streamableHttp.sessionAffinity.enabled=true", "--set", "mcp.streamableHttp.sessionAffinity.provider=aws-nlb", "--set", "mcp.service.type=LoadBalancer", "--set-json", 'mcp.service.annotations={"service.beta.kubernetes.io/aws-load-balancer-ssl-cert":"arn:test"}', succeeds=False)
        self.assertIn("TLS listeners do not support source-IP stickiness", error)

    def test_kubernetes_minimum_applies_to_install_and_upgrade(self):
        for version, preset, flags in (
                ("1.35.9", "values-ci.yaml", []),
                ("1.35.7-eks-123abcd", "values-ha.yaml", ["--is-upgrade"])):
            with self.subTest(version=version, preset=preset):
                error = self.render("--kube-version", version, *flags, preset=preset, succeeds=False)
                self.assertIn("kubeVersion", error)
                self.assertIn("1.36.0", error)

    def test_kubernetes_preview_builds_do_not_meet_the_stable_floor(self):
        for version in ("1.36.0-alpha.3", "1.36.0-beta.1", "1.36.0-rc.1"):
            with self.subTest(version=version):
                error = self.render("--kube-version", version, succeeds=False)
                self.assertIn("Kubernetes 1.36", error)
                self.assertIn(version, error)

    def test_managed_cluster_versions_match_the_chart_constraint_before_normalization(self):
        # Helm 4 normalizes --kube-version for its offline check. A live cluster
        # can supply the raw GitVersion, including a distribution suffix.
        with tempfile.TemporaryDirectory() as directory:
            chart = shutil.copytree(CHART, Path(directory) / "chart")
            (chart / "templates" / "provider-check.yaml").write_text(
                '{{- if not (semverCompare .Chart.KubeVersion .Capabilities.KubeVersion.Version) -}}'
                '{{- fail "Chart excludes this managed Kubernetes version" -}}'
                '{{- end -}}'
            )
            for version in ("v1.36.0-eks-123abcd", "v1.36.0-gke.1400", "v1.36.0+k3s1"):
                with self.subTest(version=version):
                    resources = self.render("--kube-version", version, chart=chart)
                    self.assertIsNotNone(self.mcp_container(resources))

    def test_helm_client_minimum_in_chart_validation(self):
        # Helm has no --helm-version equivalent of --kube-version. Supply only
        # the client version in a disposable chart and run its real validation.
        with tempfile.TemporaryDirectory() as directory:
            chart = shutil.copytree(CHART, Path(directory) / "chart")
            validation = chart / "templates" / "validation.yaml"
            validation.write_text(
                '{{- $_ := set . "Capabilities" (dict "KubeVersion" .Capabilities.KubeVersion '
                '"HelmVersion" (dict "Version" .Values.fixtureVersion)) -}}\n'
                + validation.read_text()
            )
            for version in ("v3.22.2", "v4.3.2", "v4.3.3-rc.1", "", "unavailable"):
                with self.subTest(version=version):
                    error = self.render("--set-string", "fixtureVersion=" + version, "--is-upgrade",
                                        chart=chart, succeeds=False)
                    self.assertIn("Helm 4.3.3", error)
                    self.assertIn(version or "unknown", error)
            for version in ("v4.3.3", "v4.3.3+build.7", "v4.4.0"):
                with self.subTest(version=version):
                    resources = self.render("--set-string", "fixtureVersion=" + version, chart=chart)
                    self.assertIsNotNone(self.mcp_container(resources))

    def test_rolling_replacements_allow_time_for_service_route_updates(self):
        for preset, version in (("values-ci.yaml", "1.36.0"), ("values-ha.yaml", "1.37.0")):
            with self.subTest(preset=preset, version=version):
                resources = self.render("--kube-version", version, preset=preset)
                spec = find_resource(resources, "Deployment", component="mcp-server")["spec"]
                self.assertEqual(spec["strategy"]["rollingUpdate"], {"maxUnavailable": 0, "maxSurge": 1})
                self.assertEqual(spec["template"]["spec"]["terminationGracePeriodSeconds"], 60)
                self.assertEqual(self.mcp_container(resources)["lifecycle"], {"preStop": {"sleep": {"seconds": 10}}})

    def test_pre_stop_sleep_respects_strategy_and_grace_period(self):
        for overrides, seconds in (
                (["mcp.preStopSleepSeconds=0"], None),
                (["mcp.terminationGracePeriodSeconds=8"], None),
                (["mcp.terminationGracePeriodSeconds=34"], 4),
                (["mcp.deploymentStrategy.type=Recreate"], None),
                (["mcp.deploymentStrategy.type=Recreate", "mcp.preStopSleepSeconds=3"], 3)):
            with self.subTest(overrides=overrides):
                args = [arg for override in overrides for arg in ("--set", override)]
                resources = self.render(*args)
                expected = {"preStop": {"sleep": {"seconds": seconds}}} if seconds else None
                self.assertEqual(self.mcp_container(resources).get("lifecycle"), expected)

    def test_pre_stop_sleep_rejects_unsafe_delays(self):
        for delay, reason in (
                ("-1", "non-negative integer"),
                ("1.5", "non-negative integer"),
                ("false", "non-negative integer"),
                ("60", "terminationGracePeriodSeconds")):
            with self.subTest(delay=delay):
                error = self.render("--set", "mcp.preStopSleepSeconds=" + delay, succeeds=False)
                self.assertIn("mcp.preStopSleepSeconds", error)
                self.assertIn(reason, error)

    def test_custom_probes_keep_listener_liveness_separate_from_readiness_health(self):
        for preset in ("values-ci.yaml", "values-ha.yaml"):
            with self.subTest(preset=preset):
                with_startup = self.mcp_container(self.render("--set", "mcp.startupProbe.enabled=true",
                                                              preset=preset))
                self.assertEqual(with_startup["startupProbe"]["httpGet"],
                                 {"path": "/actuator/health/readiness", "port": 7456})
                self.assertEqual(with_startup["startupProbe"]["timeoutSeconds"], 5)

        resources = self.render(
            "--set", "mcp.service.targetPort=8443",
            "--set", "mcp.livenessProbe.tcpSocket.port=8443",
            "--set", "mcp.readinessProbe.httpGet.port=8443",
            "--set-string", "mcp.readinessProbe.httpGet.path=/ready",
            "--set", "mcp.startupProbe.enabled=true",
            "--set", "mcp.startupProbe.httpGet.port=8443",
            "--set-string", "mcp.startupProbe.httpGet.path=/started",
            "--set", "mcp.startupProbe.timeoutSeconds=3")
        container = self.mcp_container(resources)
        self.assertEqual(container["livenessProbe"]["tcpSocket"], {"port": 8443})
        self.assertNotIn("httpGet", container["livenessProbe"])
        self.assertEqual(container["readinessProbe"]["httpGet"], {"port": 8443, "path": "/ready"})
        self.assertEqual(container["startupProbe"]["httpGet"], {"port": 8443, "path": "/started"})
        self.assertEqual(container["startupProbe"]["timeoutSeconds"], 3)
        self.assertEqual(env_values(container)["SERVER_PORT"], "8443")


if __name__ == "__main__":
    unittest.main()
