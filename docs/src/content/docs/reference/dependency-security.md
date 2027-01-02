---
title: "Dependency Security Status"
description: "Known upstream dependency findings, affected deployment layers, and the review process for MCP ZAP Server."
---

Use this page when evaluating the dependencies in a release or choosing a
runtime image. Advisory applicability depends on the resolved package, image
architecture and deployment configuration. Image publication and a successful
workflow do not establish that all dependency findings are fixed.

Use the [v0.20.0 upgrade guide](/mcp-zap-server/releases/0.20.0/) for the
PostgreSQL and companion requirements. For an older deployment, check the
[v0.19.0 guide](/mcp-zap-server/releases/0.19.0/) and the exact images in use.

## Remaining upstream findings

The v0.20.0 configuration has seven High findings across three different
environments. A package match identifies what to review. Exposure depends
on which process loads the library and what data that process accepts.

### MCP container

Debian 13 identifies `libexpat1` from Expat `2.9.0-1~deb13u1` in the
pinned runtime base as affected by four later advisories.

- [CVE-2026-117610](https://security-tracker.debian.org/tracker/CVE-2026-117610) covers a null pointer dereference.
- [CVE-2026-118370](https://security-tracker.debian.org/tracker/CVE-2026-118370) covers an integer overflow.
- [CVE-2026-137992](https://security-tracker.debian.org/tracker/CVE-2026-137992) and [CVE-2026-141595](https://security-tracker.debian.org/tracker/CVE-2026-141595) cover excessive processing during XML parsing.

[Fontconfig depends on this native library](https://packages.debian.org/trixie/libfontconfig1).
Keep font configuration and mounted fonts under operator control. Java XML
processing alone does not show that an input reaches native Expat. Check for
Debian updates on both supported architectures before changing the base image.

### ZAP host

[CVE-2024-47855](https://security.snyk.io/vuln/SNYK-JAVA-NETSFJSONLIB-8481263)
concerns resource exhaustion in `net.sf.json-lib:json-lib` 2.4.
The [companion build](https://github.com/dtkmn/mcp-zap-server/blob/main/zap-addon/build.gradle)
uses the library for ZAP API types such as `JSONObject`. ZAP supplies it at
runtime. Changing the MCP server's JSON libraries cannot patch the ZAP host.
Keep the ZAP API private to MCP, restrict untrusted inputs and limit ZAP's
resources. Review the ZAP distribution and its add-ons together when upgrading.

### Documentation build

Astro pulls in `css-select` 7.0.0 through SVGO. The advisories cover
excessive CPU use during [descendant matching (CVE-2026-156578)](https://github.com/advisories/GHSA-x933-rrqf-w5xc)
and [sibling matching (CVE-2026-160132)](https://github.com/advisories/GHSA-r9qp-v2m4-cxmf).
The site leaves [Astro SVG optimization](https://docs.astro.build/en/reference/experimental-flags/svg-optimization/)
disabled. Build from trusted assets and reassess the input boundary before
enabling that feature or processing third-party markup. The MCP runtime
image excludes the docs dependency tree.

## Dependency updates carried forward from v0.17.0 source

Compare these source updates with the package versions in your deployed image.

| Component | Advisory and scope | Source update |
| --- | --- | --- |
| Go healthcheck standard library | [GO-2026-6809 / CVE-2026-111943](https://pkg.go.dev/vuln/GO-2026-6809) affects `crypto/x509.Certificate.Verify` before Go `1.27.3` on the 1.27 branch. The configured probe uses fixed loopback HTTP, disables proxies and rejects redirects; that operation does not perform TLS certificate verification. | Build the static helper with Go `1.27.3`. Keep the Docker builder and the source module's preferred toolchain aligned. A compiler declaration alone does not update an already built binary. |
| Debian 13 `libexpat1` | [DSA-6566-1](https://security-tracker.debian.org/tracker/DSA-6566-1) provides a fixed Trixie security package, `2.9.0-1~deb13u1`. Java XML parsing alone does not establish a path to native Expat. | The selected Java 25 / Debian 13 nonroot base contains `2.9.0-1~deb13u1` for Linux AMD64 and ARM64. |

<a id="dependency-patches-in-the-v0160-candidate"></a>

## Dependency patches shipped in v0.16.0

| Component | Advisory and affected behavior | Release disposition |
| --- | --- | --- |
| PostgreSQL JDBC `42.7.12` → `42.7.14` | [GHSA-rhp9-mr79-r74h / CVE-2026-107314](https://github.com/pgjdbc/pgjdbc/security/advisories/GHSA-rhp9-mr79-r74h): an operator-supplied `requireAuth` value excluding every method, or naming none, silently allowed any authentication method. | Adopt the upstream patched driver. Supplied defaults do not set this property; deployment-specific exposure is unproven. Invalid restrictions now reject the connection; valid settings retain their behavior. Review JDBC URL overrides when upgrading. |
| Docs Zod `4.6.5` → `4.6.7` | [SNYK-JS-ZOD-20510278](https://security.snyk.io/vuln/SNYK-JS-ZOD-20510278): excessive validation issue accumulation in containers. The [upstream patch](https://github.com/colinhacks/zod/pull/6652) checks leading container size limits before parsing elements. | Refresh the existing lockfile within Astro and Sitemap's compatible ranges; no direct dependency or override is needed. This does not impose limits on every unbounded schema. Zod is used by the static docs build and is absent from the Java runtime image. |

## Standalone extension sample

The server and sample share the Spring Boot version in `gradle/libs.versions.toml`.
The v0.20.0 source selects Boot `4.2.1`.
MCP ZAP Server v0.19.0 ships with Boot `4.1.3` and Spring Framework `7.0.11`, which includes fixes for
[WebFlux request decoding](https://spring.io/security/cve-2026-59418/) and
[indexed data binding](https://spring.io/security/cve-2026-59374/).
The sample declares Spring as `compileOnly`. The server supplies it at runtime.
When building an extension separately, match the server's Spring Boot version.

## Earlier documentation cache advisories

The docs lockfile resolves `http-cache-semantics` 4.3.0. Snyk
[revoked the CVE-2026-93748 advisory](https://security.snyk.io/vuln/SNYK-JS-HTTPCACHESEMANTICS-19964068)
and lists 4.3.0 as the [fix for CVE-2026-93750](https://security.snyk.io/vuln/SNYK-JS-HTTPCACHESEMANTICS-19964064).

## Deployment boundaries

The Dockerfile pins the signed, multi-architecture
`gcr.io/distroless/java25-debian13:nonroot` base to
`sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca`.
Images built from this pin include both Debian 13 security updates on Linux
AMD64 and ARM64.

- Brotli `libbrotli1` ships at `1.1.0-2+deb13u1`. [CVE-2026-111497](https://security-tracker.debian.org/tracker/CVE-2026-111497)
- `zlib1g` ships at `1:1.3.dfsg+really1.3.1-1+deb13u1`. [CVE-2026-85091](https://security-tracker.debian.org/tracker/CVE-2026-85091)

For an existing deployment or a published scanner image, check the installed
package versions for the architecture you deploy. Nonroot execution
and restricted container privileges reduce exposure and consequences; they do
not patch libraries.
Do not mix Debian generations or remove native runtime libraries without
compatibility evidence.

The Pages workflow publishes only static `docs/dist` files. Astro's image cache
runs at build time. Reassess before introducing server-side rendering,
remote or authenticated assets, a public development server or an HTTP cache.

<a id="scanner-scope-and-historical-follow-up"></a>

## Assessing Your Build

The Snyk workflow allows finding-related test failures so it can upload SARIF.
A green workflow means the configured steps completed, not that all findings
were fixed. Inspect the actual findings and resolved dependency versions when
reviewing a release.

Assess native compiler runtime packages separately from Java dependencies. In
particular, check any installed `gcc-14` or `libstdc++` package against
[CVE-2026-95619](https://security-tracker.debian.org/tracker/CVE-2026-95619) and
[CVE-2026-102010](https://security-tracker.debian.org/tracker/CVE-2026-102010).
The absence of a scanner result does not establish that an affected operation
is unreachable or patched.

The Jackson build-tool alignment shipped in `v0.15.0`: Spring Boot tooling
resolves Jackson `3.1.7`, CycloneDX tooling `2.22.3`, and the application uses
Jackson `3.2.3`. These are separate classpaths. Assess standalone extension
samples and optional builds separately from the root Gradle project.

## Removing a finding

Retain each record until a fresh scan or supported scope assessment justifies
its changed disposition. Verify resolved packages, legitimate behavior and
actual release-image results for each supported architecture before claiming
remediation. Known dependency findings may remain in a release with documented
scope and follow-up; do not describe that release as vulnerability-free.

Remove an exception only after a complete dependency assessment no longer
needs it. Record the advisory, owner, deployment rationale and UTC expiry for
any new exception in the dependency-check configuration.
