# Third-party notices for the macOS package

MCP ZAP Server is licensed under the Apache License, Version 2.0; see the
package's `LICENSE`. Third-party components retain their own licenses.

The server runtime inventory lists dependencies by their JAR filenames under
`BOOT-INF/lib/` in the executable `app/server.jar`. It reproduces
embedded license and notice texts and supplements missing texts from the
corresponding upstream release. The embedded CycloneDX SBOM
(`META-INF/sbom/application.cdx.json`) is additional component metadata; its
build and test entries are not all redistributed runtime dependencies.

Preserve this file and the original embedded notices when redistributing the
package. The inventory must be reviewed when dependency versions or bundled
files change. This file records the identified runtime inventory and retained
notices; it does not attest to compliance for every file in the full package.

## Other bundled components

The Eclipse Temurin/OpenJDK runtime has its own `runtime/Contents/Home/NOTICE`
and `runtime/Contents/Home/legal/` files, which remain part of the package.
GPLv2 with the Classpath Exception and component-specific licenses apply.
Release and corresponding-source assets are provided by
[Adoptium's matching release](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.4.1%2B1).

ZAP 2.17.0 and its retained add-ons have their own notices in `zap/license/`,
`zap/lib/`, and the embedded contents of `zap/plugin/*.zap`. Preserve those
files. The ZAP release and source are available from
[the ZAP 2.17.0 release](https://github.com/zaproxy/zaproxy/releases/tag/v2.17.0).
The server-JAR inventory below does not enumerate the JRE, ZAP engine libraries
or ZAP add-on dependencies. Their supplemental notices are supplied in
`DISTRIBUTION_NOTICES.md`. The matching source companion and its manifest supply
version-specific source/build materials; see `SOURCE_DISTRIBUTION.md` and
`SOURCE_MANIFEST.json` for delivery and library-replacement guidance.

The OpenAI tunnel client is installed separately and is not redistributed in
this package.

## Source availability and license options

Logback offers EPL-2.0 or LGPL-2.1; this distribution uses the EPL-2.0 option.
Jakarta Annotations offers EPL-2.0 with a secondary GPL-2.0 Classpath option;
this distribution uses EPL-2.0. Their original license and notice texts are
preserved below. AspectJ is distributed under EPL-2.0 with the additional
BSD-3-Clause and Apache-1.1 texts supplied by upstream. HdrHistogram is
included under its BSD-2-Clause option; the upstream public-domain/CC0
statement is also preserved.

The matching source companion includes the EPL components' source artifacts
from the following version-specific locations. These source artifacts include
the source-file copyright and attribution notices:

- Logback 1.6.4:
  [release source](https://github.com/qos-ch/logback/tree/v_1.6.4),
  [logback-core sources](https://repo.maven.apache.org/maven2/ch/qos/logback/logback-core/1.6.4/logback-core-1.6.4-sources.jar),
  [logback-classic sources](https://repo.maven.apache.org/maven2/ch/qos/logback/logback-classic/1.6.4/logback-classic-1.6.4-sources.jar).
- AspectJ Weaver 1.9.25.1:
  [matching sources](https://repo.maven.apache.org/maven2/org/aspectj/aspectjweaver/1.9.25.1/aspectjweaver-1.9.25.1-sources.jar).
- Jakarta Annotations 3.0.0:
  [matching sources](https://repo.maven.apache.org/maven2/jakarta/annotation/jakarta.annotation-api/3.0.0/jakarta.annotation-api-3.0.0-sources.jar).

The complete EPL-2.0 text is reproduced in the embedded AspectJ and Jakarta
Annotations license sections below. Source access for these server dependencies
does not replace the separate JRE/ZAP source and notice materials.

## Server runtime JAR inventory

The license column follows the published metadata and the actual retained
license texts. Additional licenses for code incorporated inside a dependency
are reproduced in that dependency's notices below. Coordinates identify the
upstream project and version; the source links point to published source
artifacts or matching release repositories.

`ST4` 4.3.4's SBOM labels it BSD-4-Clause, but its tagged `LICENSE.txt` contains
three redistribution conditions. The actual upstream license is reproduced
below rather than replacing it with the SBOM label.

<!-- BEGIN SERVER_RUNTIME_JAR_INVENTORY -->

| Runtime JAR | Component coordinate | License | Source |
| --- | --- | --- | --- |
| `HdrHistogram-2.2.2.jar` | `org.hdrhistogram:HdrHistogram:2.2.2` | BSD-2-Clause (selected; public-domain/CC0 alternative) | [source](https://repo.maven.apache.org/maven2/org/hdrhistogram/HdrHistogram/2.2.2/HdrHistogram-2.2.2-sources.jar) |
| `HikariCP-7.0.2.jar` | `com.zaxxer:HikariCP:7.0.2` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/zaxxer/HikariCP/7.0.2/HikariCP-7.0.2-sources.jar) |
| `ST4-4.3.4.jar` | `org.antlr:ST4:4.3.4` | BSD three-clause text; see metadata note | [source](https://repo.maven.apache.org/maven2/org/antlr/ST4/4.3.4/ST4-4.3.4-sources.jar) |
| `antlr-runtime-3.5.3.jar` | `org.antlr:antlr-runtime:3.5.3` | BSD three-clause text | [source](https://repo.maven.apache.org/maven2/org/antlr/antlr-runtime/3.5.3/antlr-runtime-3.5.3-sources.jar) |
| `antlr4-runtime-4.13.1.jar` | `org.antlr:antlr4-runtime:4.13.1` | BSD-3-Clause | [source](https://repo.maven.apache.org/maven2/org/antlr/antlr4-runtime/4.13.1/antlr4-runtime-4.13.1-sources.jar) |
| `arconia-core-annotations-0.33.0.jar` | `io.arconia:arconia-core-annotations:0.33.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/arconia/arconia-core-annotations/0.33.0/arconia-core-annotations-0.33.0-sources.jar) |
| `arconia-data-jdbc-sqlite-0.33.0.jar` | `io.arconia:arconia-data-jdbc-sqlite:0.33.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/arconia/arconia-data-jdbc-sqlite/0.33.0/arconia-data-jdbc-sqlite-0.33.0-sources.jar) |
| `aspectjweaver-1.9.25.1.jar` | `org.aspectj:aspectjweaver:1.9.25.1` | EPL-2.0; included BSD-3-Clause / Apache-1.1 notices | [source](https://repo.maven.apache.org/maven2/org/aspectj/aspectjweaver/1.9.25.1/aspectjweaver-1.9.25.1-sources.jar) |
| `checker-qual-3.55.1.jar` | `org.checkerframework:checker-qual:3.55.1` | MIT | [source](https://repo.maven.apache.org/maven2/org/checkerframework/checker-qual/3.55.1/checker-qual-3.55.1-sources.jar) |
| `classmate-1.7.3.jar` | `com.fasterxml:classmate:1.7.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/fasterxml/classmate/1.7.3/classmate-1.7.3-sources.jar) |
| `commons-logging-1.3.6.jar` | `commons-logging:commons-logging:1.3.6` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/commons-logging/commons-logging/1.3.6/commons-logging-1.3.6-sources.jar) |
| `context-propagation-1.2.1.jar` | `io.micrometer:context-propagation:1.2.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/micrometer/context-propagation/1.2.1/context-propagation-1.2.1-sources.jar) |
| `flyway-core-12.4.0.jar` | `org.flywaydb:flyway-core:12.4.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/flywaydb/flyway-core/12.4.0/flyway-core-12.4.0-sources.jar) |
| `flyway-database-postgresql-12.4.0.jar` | `org.flywaydb:flyway-database-postgresql:12.4.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/flywaydb/flyway-database-postgresql/12.4.0/flyway-database-postgresql-12.4.0-sources.jar) |
| `hibernate-validator-9.1.3.Final.jar` | `org.hibernate.validator:hibernate-validator:9.1.3.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/hibernate/validator/hibernate-validator/9.1.3.Final/hibernate-validator-9.1.3.Final-sources.jar) |
| `itu-1.14.0.jar` | `com.ethlo.time:itu:1.14.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/ethlo/time/itu/1.14.0/itu-1.14.0-sources.jar) |
| `jackson-annotations-2.22.jar` | `com.fasterxml.jackson.core:jackson-annotations:2.22` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/fasterxml/jackson/core/jackson-annotations/2.22/jackson-annotations-2.22-sources.jar) |
| `jackson-core-3.2.3.jar` | `tools.jackson.core:jackson-core:3.2.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/tools/jackson/core/jackson-core/3.2.3/jackson-core-3.2.3-sources.jar) |
| `jackson-databind-3.2.3.jar` | `tools.jackson.core:jackson-databind:3.2.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/tools/jackson/core/jackson-databind/3.2.3/jackson-databind-3.2.3-sources.jar) |
| `jackson-dataformat-yaml-3.2.3.jar` | `tools.jackson.dataformat:jackson-dataformat-yaml:3.2.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/tools/jackson/dataformat/jackson-dataformat-yaml/3.2.3/jackson-dataformat-yaml-3.2.3-sources.jar) |
| `jakarta.annotation-api-3.0.0.jar` | `jakarta.annotation:jakarta.annotation-api:3.0.0` | EPL-2.0 (selected; GPL-2.0 Classpath alternative) | [source](https://repo.maven.apache.org/maven2/jakarta/annotation/jakarta.annotation-api/3.0.0/jakarta.annotation-api-3.0.0-sources.jar) |
| `jakarta.validation-api-3.1.1.jar` | `jakarta.validation:jakarta.validation-api:3.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/jakarta/validation/jakarta.validation-api/3.1.1/jakarta.validation-api-3.1.1-sources.jar) |
| `jboss-logging-3.6.3.Final.jar` | `org.jboss.logging:jboss-logging:3.6.3.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/jboss/logging/jboss-logging/3.6.3.Final/jboss-logging-3.6.3.Final-sources.jar) |
| `jdom2-2.0.6.1.jar` | `org.jdom:jdom2:2.0.6.1` | JDOM license; full text below | [source](https://repo.maven.apache.org/maven2/org/jdom/jdom2/2.0.6.1/jdom2-2.0.6.1-sources.jar) |
| `json-schema-validator-3.0.0.jar` | `com.networknt:json-schema-validator:3.0.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/networknt/json-schema-validator/3.0.0/json-schema-validator-3.0.0-sources.jar) |
| `jsonschema-generator-5.0.0.jar` | `com.github.victools:jsonschema-generator:5.0.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/github/victools/jsonschema-generator/5.0.0/jsonschema-generator-5.0.0-sources.jar) |
| `jsonschema-module-jackson-5.0.0.jar` | `com.github.victools:jsonschema-module-jackson:5.0.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/github/victools/jsonschema-module-jackson/5.0.0/jsonschema-module-jackson-5.0.0-sources.jar) |
| `jsonschema-module-swagger-2-5.0.0.jar` | `com.github.victools:jsonschema-module-swagger-2:5.0.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/github/victools/jsonschema-module-swagger-2/5.0.0/jsonschema-module-swagger-2-5.0.0-sources.jar) |
| `jspecify-1.0.1.jar` | `org.jspecify:jspecify:1.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/jspecify/jspecify/1.0.1/jspecify-1.0.1-sources.jar) |
| `jtokkit-1.1.0.jar` | `com.knuddels:jtokkit:1.1.0` | MIT | [source](https://repo.maven.apache.org/maven2/com/knuddels/jtokkit/1.1.0/jtokkit-1.1.0-sources.jar) |
| `jul-to-slf4j-2.0.18.jar` | `org.slf4j:jul-to-slf4j:2.0.18` | MIT | [source](https://repo.maven.apache.org/maven2/org/slf4j/jul-to-slf4j/2.0.18/jul-to-slf4j-2.0.18-sources.jar) |
| `log4j-api-2.25.5.jar` | `org.apache.logging.log4j:log4j-api:2.25.5` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/apache/logging/log4j/log4j-api/2.25.5/log4j-api-2.25.5-sources.jar) |
| `log4j-to-slf4j-2.25.5.jar` | `org.apache.logging.log4j:log4j-to-slf4j:2.25.5` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/apache/logging/log4j/log4j-to-slf4j/2.25.5/log4j-to-slf4j-2.25.5-sources.jar) |
| `logback-classic-1.6.4.jar` | `ch.qos.logback:logback-classic:1.6.4` | EPL-2.0 (selected; LGPL-2.1 alternative) | [source](https://repo.maven.apache.org/maven2/ch/qos/logback/logback-classic/1.6.4/logback-classic-1.6.4-sources.jar) |
| `logback-core-1.6.4.jar` | `ch.qos.logback:logback-core:1.6.4` | EPL-2.0 (selected; LGPL-2.1 alternative) | [source](https://repo.maven.apache.org/maven2/ch/qos/logback/logback-core/1.6.4/logback-core-1.6.4-sources.jar) |
| `mcp-2.0.0.jar` | `io.modelcontextprotocol.sdk:mcp:2.0.0` | MIT | [source](https://github.com/modelcontextprotocol/java-sdk/tree/v2.0.0) |
| `mcp-core-2.0.0.jar` | `io.modelcontextprotocol.sdk:mcp-core:2.0.0` | MIT | [source](https://repo.maven.apache.org/maven2/io/modelcontextprotocol/sdk/mcp-core/2.0.0/mcp-core-2.0.0-sources.jar) |
| `mcp-gateway-core-0.11.0.jar` | `io.github.dtkmn:mcp-gateway-core:0.11.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/github/dtkmn/mcp-gateway-core/0.11.0/mcp-gateway-core-0.11.0-sources.jar) |
| `mcp-gateway-spring-webflux-0.11.0.jar` | `io.github.dtkmn:mcp-gateway-spring-webflux:0.11.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/github/dtkmn/mcp-gateway-spring-webflux/0.11.0/mcp-gateway-spring-webflux-0.11.0-sources.jar) |
| `mcp-json-jackson3-2.0.0.jar` | `io.modelcontextprotocol.sdk:mcp-json-jackson3:2.0.0` | MIT | [source](https://repo.maven.apache.org/maven2/io/modelcontextprotocol/sdk/mcp-json-jackson3/2.0.0/mcp-json-jackson3-2.0.0-sources.jar) |
| `mcp-spring-webflux-2.0.1.jar` | `org.springframework.ai:mcp-spring-webflux:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/mcp-spring-webflux/2.0.1/mcp-spring-webflux-2.0.1-sources.jar) |
| `micrometer-commons-1.17.1.jar` | `io.micrometer:micrometer-commons:1.17.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/micrometer/micrometer-commons/1.17.1/micrometer-commons-1.17.1-sources.jar) |
| `micrometer-core-1.17.1.jar` | `io.micrometer:micrometer-core:1.17.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/micrometer/micrometer-core/1.17.1/micrometer-core-1.17.1-sources.jar) |
| `micrometer-jakarta9-1.17.1.jar` | `io.micrometer:micrometer-jakarta9:1.17.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/micrometer/micrometer-jakarta9/1.17.1/micrometer-jakarta9-1.17.1-sources.jar) |
| `micrometer-observation-1.17.1.jar` | `io.micrometer:micrometer-observation:1.17.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/micrometer/micrometer-observation/1.17.1/micrometer-observation-1.17.1-sources.jar) |
| `micrometer-registry-prometheus-1.17.1.jar` | `io.micrometer:micrometer-registry-prometheus:1.17.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/micrometer/micrometer-registry-prometheus/1.17.1/micrometer-registry-prometheus-1.17.1-sources.jar) |
| `netty-buffer-4.2.18.Final.jar` | `io.netty:netty-buffer:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-buffer/4.2.18.Final/netty-buffer-4.2.18.Final-sources.jar) |
| `netty-codec-base-4.2.18.Final.jar` | `io.netty:netty-codec-base:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-base/4.2.18.Final/netty-codec-base-4.2.18.Final-sources.jar) |
| `netty-codec-classes-quic-4.2.18.Final.jar` | `io.netty:netty-codec-classes-quic:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-classes-quic/4.2.18.Final/netty-codec-classes-quic-4.2.18.Final-sources.jar) |
| `netty-codec-compression-4.2.18.Final.jar` | `io.netty:netty-codec-compression:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-compression/4.2.18.Final/netty-codec-compression-4.2.18.Final-sources.jar) |
| `netty-codec-dns-4.2.18.Final.jar` | `io.netty:netty-codec-dns:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-dns/4.2.18.Final/netty-codec-dns-4.2.18.Final-sources.jar) |
| `netty-codec-http-4.2.18.Final.jar` | `io.netty:netty-codec-http:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-http/4.2.18.Final/netty-codec-http-4.2.18.Final-sources.jar) |
| `netty-codec-http2-4.2.18.Final.jar` | `io.netty:netty-codec-http2:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-http2/4.2.18.Final/netty-codec-http2-4.2.18.Final-sources.jar) |
| `netty-codec-http3-4.2.18.Final.jar` | `io.netty:netty-codec-http3:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-http3/4.2.18.Final/netty-codec-http3-4.2.18.Final-sources.jar) |
| `netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar` | `io.netty:netty-codec-native-quic:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-native-quic/4.2.18.Final/netty-codec-native-quic-4.2.18.Final-sources.jar) |
| `netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar` | `io.netty:netty-codec-native-quic:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-native-quic/4.2.18.Final/netty-codec-native-quic-4.2.18.Final-sources.jar) |
| `netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar` | `io.netty:netty-codec-native-quic:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-native-quic/4.2.18.Final/netty-codec-native-quic-4.2.18.Final-sources.jar) |
| `netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar` | `io.netty:netty-codec-native-quic:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-native-quic/4.2.18.Final/netty-codec-native-quic-4.2.18.Final-sources.jar) |
| `netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar` | `io.netty:netty-codec-native-quic:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-native-quic/4.2.18.Final/netty-codec-native-quic-4.2.18.Final-sources.jar) |
| `netty-codec-socks-4.2.18.Final.jar` | `io.netty:netty-codec-socks:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-codec-socks/4.2.18.Final/netty-codec-socks-4.2.18.Final-sources.jar) |
| `netty-common-4.2.18.Final.jar` | `io.netty:netty-common:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-common/4.2.18.Final/netty-common-4.2.18.Final-sources.jar) |
| `netty-handler-4.2.18.Final.jar` | `io.netty:netty-handler:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-handler/4.2.18.Final/netty-handler-4.2.18.Final-sources.jar) |
| `netty-handler-proxy-4.2.18.Final.jar` | `io.netty:netty-handler-proxy:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-handler-proxy/4.2.18.Final/netty-handler-proxy-4.2.18.Final-sources.jar) |
| `netty-resolver-4.2.18.Final.jar` | `io.netty:netty-resolver:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-resolver/4.2.18.Final/netty-resolver-4.2.18.Final-sources.jar) |
| `netty-resolver-dns-4.2.18.Final.jar` | `io.netty:netty-resolver-dns:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-resolver-dns/4.2.18.Final/netty-resolver-dns-4.2.18.Final-sources.jar) |
| `netty-resolver-dns-classes-macos-4.2.18.Final.jar` | `io.netty:netty-resolver-dns-classes-macos:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-resolver-dns-classes-macos/4.2.18.Final/netty-resolver-dns-classes-macos-4.2.18.Final-sources.jar) |
| `netty-resolver-dns-native-macos-4.2.18.Final-osx-x86_64.jar` | `io.netty:netty-resolver-dns-native-macos:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-resolver-dns-native-macos/4.2.18.Final/netty-resolver-dns-native-macos-4.2.18.Final-sources.jar) |
| `netty-transport-4.2.18.Final.jar` | `io.netty:netty-transport:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-transport/4.2.18.Final/netty-transport-4.2.18.Final-sources.jar) |
| `netty-transport-classes-epoll-4.2.18.Final.jar` | `io.netty:netty-transport-classes-epoll:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-transport-classes-epoll/4.2.18.Final/netty-transport-classes-epoll-4.2.18.Final-sources.jar) |
| `netty-transport-native-epoll-4.2.18.Final-linux-x86_64.jar` | `io.netty:netty-transport-native-epoll:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-transport-native-epoll/4.2.18.Final/netty-transport-native-epoll-4.2.18.Final-sources.jar) |
| `netty-transport-native-unix-common-4.2.18.Final.jar` | `io.netty:netty-transport-native-unix-common:4.2.18.Final` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/netty/netty-transport-native-unix-common/4.2.18.Final/netty-transport-native-unix-common-4.2.18.Final-sources.jar) |
| `nimbus-jose-jwt-10.9.1.jar` | `com.nimbusds:nimbus-jose-jwt:10.9.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/com/nimbusds/nimbus-jose-jwt/10.9.1/nimbus-jose-jwt-10.9.1-sources.jar) |
| `postgresql-42.7.14.jar` | `org.postgresql:postgresql:42.7.14` | BSD-2-Clause | [source](https://repo.maven.apache.org/maven2/org/postgresql/postgresql/42.7.14/postgresql-42.7.14-sources.jar) |
| `prometheus-metrics-config-1.7.0.jar` | `io.prometheus:prometheus-metrics-config:1.7.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/prometheus/prometheus-metrics-config/1.7.0/prometheus-metrics-config-1.7.0-sources.jar) |
| `prometheus-metrics-core-1.7.0.jar` | `io.prometheus:prometheus-metrics-core:1.7.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/prometheus/prometheus-metrics-core/1.7.0/prometheus-metrics-core-1.7.0-sources.jar) |
| `prometheus-metrics-exposition-formats-1.7.0.jar` | `io.prometheus:prometheus-metrics-exposition-formats:1.7.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/prometheus/prometheus-metrics-exposition-formats/1.7.0/prometheus-metrics-exposition-formats-1.7.0-sources.jar) |
| `prometheus-metrics-exposition-textformats-1.7.0.jar` | `io.prometheus:prometheus-metrics-exposition-textformats:1.7.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/prometheus/prometheus-metrics-exposition-textformats/1.7.0/prometheus-metrics-exposition-textformats-1.7.0-sources.jar) |
| `prometheus-metrics-model-1.7.0.jar` | `io.prometheus:prometheus-metrics-model:1.7.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/prometheus/prometheus-metrics-model/1.7.0/prometheus-metrics-model-1.7.0-sources.jar) |
| `prometheus-metrics-tracer-common-1.7.0.jar` | `io.prometheus:prometheus-metrics-tracer-common:1.7.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/prometheus/prometheus-metrics-tracer-common/1.7.0/prometheus-metrics-tracer-common-1.7.0-sources.jar) |
| `reactive-streams-1.0.4.jar` | `org.reactivestreams:reactive-streams:1.0.4` | MIT-0 | [source](https://repo.maven.apache.org/maven2/org/reactivestreams/reactive-streams/1.0.4/reactive-streams-1.0.4-sources.jar) |
| `reactor-core-3.8.7.jar` | `io.projectreactor:reactor-core:3.8.7` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/projectreactor/reactor-core/3.8.7/reactor-core-3.8.7-sources.jar) |
| `reactor-netty-core-1.3.7.jar` | `io.projectreactor.netty:reactor-netty-core:1.3.7` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/projectreactor/netty/reactor-netty-core/1.3.7/reactor-netty-core-1.3.7-sources.jar) |
| `reactor-netty-http-1.3.7.jar` | `io.projectreactor.netty:reactor-netty-http:1.3.7` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/projectreactor/netty/reactor-netty-http/1.3.7/reactor-netty-http-1.3.7-sources.jar) |
| `slf4j-api-2.0.18.jar` | `org.slf4j:slf4j-api:2.0.18` | MIT | [source](https://repo.maven.apache.org/maven2/org/slf4j/slf4j-api/2.0.18/slf4j-api-2.0.18-sources.jar) |
| `snakeyaml-2.6.jar` | `org.yaml:snakeyaml:2.6` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/yaml/snakeyaml/2.6/snakeyaml-2.6-sources.jar) |
| `snakeyaml-engine-3.0.1.jar` | `org.snakeyaml:snakeyaml-engine:3.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/snakeyaml/snakeyaml-engine/3.0.1/snakeyaml-engine-3.0.1-sources.jar) |
| `spring-ai-autoconfigure-mcp-server-common-2.0.1.jar` | `org.springframework.ai:spring-ai-autoconfigure-mcp-server-common:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-autoconfigure-mcp-server-common/2.0.1/spring-ai-autoconfigure-mcp-server-common-2.0.1-sources.jar) |
| `spring-ai-autoconfigure-mcp-server-webflux-2.0.1.jar` | `org.springframework.ai:spring-ai-autoconfigure-mcp-server-webflux:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-autoconfigure-mcp-server-webflux/2.0.1/spring-ai-autoconfigure-mcp-server-webflux-2.0.1-sources.jar) |
| `spring-ai-commons-2.0.1.jar` | `org.springframework.ai:spring-ai-commons:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-commons/2.0.1/spring-ai-commons-2.0.1-sources.jar) |
| `spring-ai-mcp-2.0.1.jar` | `org.springframework.ai:spring-ai-mcp:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-mcp/2.0.1/spring-ai-mcp-2.0.1-sources.jar) |
| `spring-ai-mcp-annotations-2.0.1.jar` | `org.springframework.ai:spring-ai-mcp-annotations:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-mcp-annotations/2.0.1/spring-ai-mcp-annotations-2.0.1-sources.jar) |
| `spring-ai-model-2.0.1.jar` | `org.springframework.ai:spring-ai-model:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-model/2.0.1/spring-ai-model-2.0.1-sources.jar) |
| `spring-ai-starter-mcp-server-webflux-2.0.1.jar` | `org.springframework.ai:spring-ai-starter-mcp-server-webflux:2.0.1` | Apache-2.0 | [source](https://github.com/spring-projects/spring-ai/tree/v2.0.1/starters/spring-ai-starter-mcp-server-webflux) |
| `spring-ai-template-st-2.0.1.jar` | `org.springframework.ai:spring-ai-template-st:2.0.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-template-st/2.0.1/spring-ai-template-st-2.0.1-sources.jar) |
| `spring-aop-7.0.9.jar` | `org.springframework:spring-aop:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-aop/7.0.9/spring-aop-7.0.9-sources.jar) |
| `spring-beans-7.0.9.jar` | `org.springframework:spring-beans:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-beans/7.0.9/spring-beans-7.0.9-sources.jar) |
| `spring-boot-4.1.1.jar` | `org.springframework.boot:spring-boot:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot/4.1.1/spring-boot-4.1.1-sources.jar) |
| `spring-boot-actuator-4.1.1.jar` | `org.springframework.boot:spring-boot-actuator:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-actuator/4.1.1/spring-boot-actuator-4.1.1-sources.jar) |
| `spring-boot-actuator-autoconfigure-4.1.1.jar` | `org.springframework.boot:spring-boot-actuator-autoconfigure:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-actuator-autoconfigure/4.1.1/spring-boot-actuator-autoconfigure-4.1.1-sources.jar) |
| `spring-boot-autoconfigure-4.1.1.jar` | `org.springframework.boot:spring-boot-autoconfigure:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-autoconfigure/4.1.1/spring-boot-autoconfigure-4.1.1-sources.jar) |
| `spring-boot-data-commons-4.1.3.jar` | `org.springframework.boot:spring-boot-data-commons:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-data-commons/4.1.3/spring-boot-data-commons-4.1.3-sources.jar) |
| `spring-boot-data-jdbc-4.1.3.jar` | `org.springframework.boot:spring-boot-data-jdbc:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-data-jdbc/4.1.3/spring-boot-data-jdbc-4.1.3-sources.jar) |
| `spring-boot-flyway-4.1.3.jar` | `org.springframework.boot:spring-boot-flyway:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-flyway/4.1.3/spring-boot-flyway-4.1.3-sources.jar) |
| `spring-boot-health-4.1.1.jar` | `org.springframework.boot:spring-boot-health:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-health/4.1.1/spring-boot-health-4.1.1-sources.jar) |
| `spring-boot-http-codec-4.1.1.jar` | `org.springframework.boot:spring-boot-http-codec:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-http-codec/4.1.1/spring-boot-http-codec-4.1.1-sources.jar) |
| `spring-boot-jackson-4.1.1.jar` | `org.springframework.boot:spring-boot-jackson:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-jackson/4.1.1/spring-boot-jackson-4.1.1-sources.jar) |
| `spring-boot-jarmode-tools-4.1.1.jar` | `org.springframework.boot:spring-boot-jarmode-tools:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-jarmode-tools/4.1.1/spring-boot-jarmode-tools-4.1.1-sources.jar) |
| `spring-boot-jdbc-4.1.3.jar` | `org.springframework.boot:spring-boot-jdbc:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-jdbc/4.1.3/spring-boot-jdbc-4.1.3-sources.jar) |
| `spring-boot-micrometer-metrics-4.1.1.jar` | `org.springframework.boot:spring-boot-micrometer-metrics:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-micrometer-metrics/4.1.1/spring-boot-micrometer-metrics-4.1.1-sources.jar) |
| `spring-boot-micrometer-observation-4.1.1.jar` | `org.springframework.boot:spring-boot-micrometer-observation:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-micrometer-observation/4.1.1/spring-boot-micrometer-observation-4.1.1-sources.jar) |
| `spring-boot-netty-4.1.1.jar` | `org.springframework.boot:spring-boot-netty:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-netty/4.1.1/spring-boot-netty-4.1.1-sources.jar) |
| `spring-boot-persistence-4.1.3.jar` | `org.springframework.boot:spring-boot-persistence:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-persistence/4.1.3/spring-boot-persistence-4.1.3-sources.jar) |
| `spring-boot-reactor-4.1.1.jar` | `org.springframework.boot:spring-boot-reactor:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-reactor/4.1.1/spring-boot-reactor-4.1.1-sources.jar) |
| `spring-boot-reactor-netty-4.1.1.jar` | `org.springframework.boot:spring-boot-reactor-netty:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-reactor-netty/4.1.1/spring-boot-reactor-netty-4.1.1-sources.jar) |
| `spring-boot-security-4.1.1.jar` | `org.springframework.boot:spring-boot-security:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-security/4.1.1/spring-boot-security-4.1.1-sources.jar) |
| `spring-boot-security-oauth2-resource-server-4.1.1.jar` | `org.springframework.boot:spring-boot-security-oauth2-resource-server:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-security-oauth2-resource-server/4.1.1/spring-boot-security-oauth2-resource-server-4.1.1-sources.jar) |
| `spring-boot-sql-4.1.3.jar` | `org.springframework.boot:spring-boot-sql:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-sql/4.1.3/spring-boot-sql-4.1.3-sources.jar) |
| `spring-boot-transaction-4.1.3.jar` | `org.springframework.boot:spring-boot-transaction:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-transaction/4.1.3/spring-boot-transaction-4.1.3-sources.jar) |
| `spring-boot-validation-4.1.1.jar` | `org.springframework.boot:spring-boot-validation:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-validation/4.1.1/spring-boot-validation-4.1.1-sources.jar) |
| `spring-boot-web-server-4.1.1.jar` | `org.springframework.boot:spring-boot-web-server:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-web-server/4.1.1/spring-boot-web-server-4.1.1-sources.jar) |
| `spring-boot-webflux-4.1.1.jar` | `org.springframework.boot:spring-boot-webflux:4.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-webflux/4.1.1/spring-boot-webflux-4.1.1-sources.jar) |
| `spring-context-7.0.9.jar` | `org.springframework:spring-context:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-context/7.0.9/spring-context-7.0.9-sources.jar) |
| `spring-core-7.0.9.jar` | `org.springframework:spring-core:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-core/7.0.9/spring-core-7.0.9-sources.jar) |
| `spring-data-commons-4.1.3.jar` | `org.springframework.data:spring-data-commons:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-commons/4.1.3/spring-data-commons-4.1.3-sources.jar) |
| `spring-data-jdbc-4.1.3.jar` | `org.springframework.data:spring-data-jdbc:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-jdbc/4.1.3/spring-data-jdbc-4.1.3-sources.jar) |
| `spring-data-relational-4.1.3.jar` | `org.springframework.data:spring-data-relational:4.1.3` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-relational/4.1.3/spring-data-relational-4.1.3-sources.jar) |
| `spring-expression-7.0.9.jar` | `org.springframework:spring-expression:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-expression/7.0.9/spring-expression-7.0.9-sources.jar) |
| `spring-jdbc-7.0.11.jar` | `org.springframework:spring-jdbc:7.0.11` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-jdbc/7.0.11/spring-jdbc-7.0.11-sources.jar) |
| `spring-messaging-7.0.9.jar` | `org.springframework:spring-messaging:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-messaging/7.0.9/spring-messaging-7.0.9-sources.jar) |
| `spring-security-config-7.1.1.jar` | `org.springframework.security:spring-security-config:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-config/7.1.1/spring-security-config-7.1.1-sources.jar) |
| `spring-security-core-7.1.1.jar` | `org.springframework.security:spring-security-core:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-core/7.1.1/spring-security-core-7.1.1-sources.jar) |
| `spring-security-crypto-7.1.1.jar` | `org.springframework.security:spring-security-crypto:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-crypto/7.1.1/spring-security-crypto-7.1.1-sources.jar) |
| `spring-security-oauth2-core-7.1.1.jar` | `org.springframework.security:spring-security-oauth2-core:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-oauth2-core/7.1.1/spring-security-oauth2-core-7.1.1-sources.jar) |
| `spring-security-oauth2-jose-7.1.1.jar` | `org.springframework.security:spring-security-oauth2-jose:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-oauth2-jose/7.1.1/spring-security-oauth2-jose-7.1.1-sources.jar) |
| `spring-security-oauth2-resource-server-7.1.1.jar` | `org.springframework.security:spring-security-oauth2-resource-server:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-oauth2-resource-server/7.1.1/spring-security-oauth2-resource-server-7.1.1-sources.jar) |
| `spring-security-web-7.1.1.jar` | `org.springframework.security:spring-security-web:7.1.1` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/security/spring-security-web/7.1.1/spring-security-web-7.1.1-sources.jar) |
| `spring-tx-7.0.11.jar` | `org.springframework:spring-tx:7.0.11` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-tx/7.0.11/spring-tx-7.0.11-sources.jar) |
| `spring-web-7.0.9.jar` | `org.springframework:spring-web:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-web/7.0.9/spring-web-7.0.9-sources.jar) |
| `spring-webflux-7.0.9.jar` | `org.springframework:spring-webflux:7.0.9` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/springframework/spring-webflux/7.0.9/spring-webflux-7.0.9-sources.jar) |
| `sqlite-jdbc-3.53.4.0.jar` | `org.xerial:sqlite-jdbc:3.53.4.0` | Apache-2.0 and BSD-2-Clause (Zentus code) | [source](https://repo.maven.apache.org/maven2/org/xerial/sqlite-jdbc/3.53.4.0/sqlite-jdbc-3.53.4.0-sources.jar) |
| `swagger-annotations-jakarta-2.2.38.jar` | `io.swagger.core.v3:swagger-annotations-jakarta:2.2.38` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/io/swagger/core/v3/swagger-annotations-jakarta/2.2.38/swagger-annotations-jakarta-2.2.38-sources.jar) |
| `tomcat-embed-el-11.0.24.jar` | `org.apache.tomcat.embed:tomcat-embed-el:11.0.24` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/apache/tomcat/embed/tomcat-embed-el/11.0.24/tomcat-embed-el-11.0.24-sources.jar) |
| `zap-clientapi-1.17.0.jar` | `org.zaproxy:zap-clientapi:1.17.0` | Apache-2.0 | [source](https://repo.maven.apache.org/maven2/org/zaproxy/zap-clientapi/1.17.0/zap-clientapi-1.17.0-sources.jar) |

<!-- END SERVER_RUNTIME_JAR_INVENTORY -->

Spring Boot 4.1.1 loader classes are also embedded directly in `app/server.jar`.
The Spring Boot license and notice reproduced below apply to those classes as
well as the Spring Boot dependency JARs.

## Embedded license and notice texts

The following distinct texts are reproduced from the actual distributed
runtime JARs. Identical texts shared by multiple JARs are included once and
mapped to all original locations. Only line endings and trailing whitespace
are normalized. The original files remain embedded in the dependency JARs.
The Netty license and notice collection reproduced here applies across the
bundled Netty 4.2.18.Final modules, including modules that do not embed their
own copy of that collection.

### E001: LICENSE

Original locations:

- `BOOT-INF/lib/mcp-gateway-spring-webflux-0.11.0.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/mcp-gateway-core-0.11.0.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/jackson-core-3.2.3.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/jackson-databind-3.2.3.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/jackson-annotations-2.22.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/tomcat-embed-el-11.0.24.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/hibernate-validator-9.1.3.Final.jar!/META-INF/license.txt`
- `BOOT-INF/lib/log4j-to-slf4j-2.25.5.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/log4j-api-2.25.5.jar!/META-INF/LICENSE`

````text
Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright [yyyy] [name of copyright owner]

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
````

### E002: LICENSE.txt

Original locations:

- `BOOT-INF/lib/spring-boot-security-oauth2-resource-server-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-security-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-security-config-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-security-oauth2-resource-server-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-security-web-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-security-oauth2-jose-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-security-oauth2-core-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-security-core-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-health-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-validation-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-reactor-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-webflux-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-actuator-autoconfigure-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-autoconfigure-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-micrometer-metrics-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-actuator-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-jackson-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-reactor-netty-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-web-server-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-http-codec-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-micrometer-observation-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-netty-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-4.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/micrometer-registry-prometheus-1.17.1.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/micrometer-jakarta9-1.17.1.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/micrometer-core-1.17.1.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/micrometer-observation-1.17.1.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/reactor-netty-http-1.3.7.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/reactor-netty-core-1.3.7.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/reactor-core-3.8.7.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/micrometer-commons-1.17.1.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/context-propagation-1.2.1.jar!/META-INF/LICENSE`
- `BOOT-INF/lib/spring-security-crypto-7.1.1.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.hpack.txt`
- `BOOT-INF/lib/spring-boot-jarmode-tools-4.1.1.jar!/META-INF/LICENSE.txt`


- `BOOT-INF/lib/spring-boot-data-commons-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-data-jdbc-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-flyway-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-jdbc-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-persistence-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-sql-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-boot-transaction-4.1.3.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/spring-data-commons-4.1.3.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-data-jdbc-4.1.3.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-data-relational-4.1.3.jar!/META-INF/license.txt`

````text
Apache License
                           Version 2.0, January 2004
                        https://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "{}"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright {yyyy} {name of copyright owner}

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       https://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
````

### E003: NOTICE.txt

Original locations:

- `BOOT-INF/lib/spring-boot-security-oauth2-resource-server-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-security-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-health-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-validation-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-reactor-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-webflux-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-actuator-autoconfigure-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-autoconfigure-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-micrometer-metrics-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-actuator-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-jackson-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-reactor-netty-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-web-server-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-http-codec-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-micrometer-observation-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-netty-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-4.1.1.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-jarmode-tools-4.1.1.jar!/META-INF/NOTICE.txt`

````text
Spring Boot 4.1.1
Copyright (c) 2012-2026 VMware, Inc.

This product is licensed to you under the Apache License, Version 2.0
(the "License"). You may not use this product except in compliance with
the License.
````

### E004: license.txt

Original locations:

- `BOOT-INF/lib/spring-context-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-aop-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-webflux-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-web-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-messaging-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-beans-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-expression-7.0.9.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-core-7.0.9.jar!/META-INF/license.txt`

````text
Apache License
                           Version 2.0, January 2004
                        https://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright [yyyy] [name of copyright owner]

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       https://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.


=======================================================================

SPRING FRAMEWORK 7.0.9 SUBCOMPONENTS:

Spring Framework 7.0.9 includes a number of subcomponents
with separate copyright notices and license terms. The product that
includes this file does not necessarily use all the open source
subcomponents referred to below. Your use of the source
code for these subcomponents is subject to the terms and
conditions of the following licenses.


>>> ASM 9.9.1 (org.ow2.asm:asm:9.9.1):

Copyright (c) 2000-2011 INRIA, France Telecom
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright
   notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
   notice, this list of conditions and the following disclaimer in the
   documentation and/or other materials provided with the distribution.

3. Neither the name of the copyright holders nor the names of its
   contributors may be used to endorse or promote products derived from
   this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF
THE POSSIBILITY OF SUCH DAMAGE.

Copyright (c) 1999-2009, OW2 Consortium <https://www.ow2.org/>


>>> CGLIB 3.3 (cglib:cglib:3.3):

Per the LICENSE file in the CGLIB distribution, CGLIB 3.3 is licensed
under the Apache License, version 2.0, the text of which is included above.


>>> JavaPoet 0.10.0 (com.palantir.javapoet:javapoet:0.10.0):

Per the LICENSE file in the JavaPoet distribution, JavaPoet 0.10.0 is licensed
under the Apache License, version 2.0, the text of which is included above.


>>> Objenesis 3.5 (org.objenesis:objenesis:3.5):

Per the LICENSE file in the Objenesis distribution downloaded from
http://objenesis.org/download.html, Objenesis 3.5 is licensed under the
Apache License, version 2.0, the text of which is included above.

Per the NOTICE file in the Objenesis distribution downloaded from
http://objenesis.org/download.html and corresponding to section 4d of the
Apache License, Version 2.0, in this case for Objenesis:

Objenesis
Copyright 2006-2026 Joe Walnes, Henri Tremblay, Leonardo Mesquita


===============================================================================

To the extent any open source components are licensed under the EPL and/or
other similar licenses that require the source code and/or modifications to
source code to be made available (as would be noted above), you may obtain a
copy of the source code corresponding to the binaries for such open source
components and modifications thereto, if any, (the "Source Files"), by
downloading the Source Files from https://spring.io/projects, Pivotal's website
at https://network.pivotal.io/open-source, or by sending a request, with your
name and address to: Pivotal Software, Inc., 875 Howard Street, 5th floor, San
Francisco, CA 94103, Attention: General Counsel. All such requests should
clearly specify: OPEN SOURCE FILES REQUEST, Attention General Counsel. Pivotal
can mail a copy of the Source Files to you on a CD or equivalent physical
medium.

This offer to obtain a copy of the Source Files is valid for three years from
the date you acquired this Software product. Alternatively, the Source Files
may accompany the Software.
````

### E005: notice.txt

Original locations:

- `BOOT-INF/lib/spring-context-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-aop-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-webflux-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-web-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-messaging-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-beans-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-expression-7.0.9.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-core-7.0.9.jar!/META-INF/notice.txt`

````text
Spring Framework 7.0.9
Copyright (c) 2002-2026 Pivotal, Inc.

This product is licensed to you under the Apache License, Version 2.0
(the "License"). You may not use this product except in compliance with
the License.

This product may include a number of subcomponents with separate
copyright notices and license terms. Your use of the source code for
these subcomponents is subject to the terms and conditions of the
subcomponent's license, as noted in the license.txt file.
````

### E006: LICENSE-AspectJ.adoc

Original locations:

- `BOOT-INF/lib/aspectjweaver-1.9.25.1.jar!/LICENSE-AspectJ.adoc`

````text
SPDX-License-Identifier: EPL-2.0 AND BSD-3-Clause AND Apache-1.1

= AspectJ^TM^ Compiler and Core Tools License

Source code for these binaries is available from https://eclipse.org/aspectj

== EPL-2.0

The Eclipse Foundation makes available all content in this distribution
("Content"). Unless otherwise indicated below, the Content is provided
to you under the terms and conditions of the Eclipse Public License
Version v 2.0 ("EPL"). A copy of the EPL is available at
link:[https://www.eclipse.org/org/documents/epl-2.0/EPL-2.0.txt].
For purposes of the EPL, "Program" will mean the Content.

If you did not receive this Content directly from the Eclipse
Foundation, the Content is being redistributed by another party
("Redistributor") and different terms and conditions may apply to your
use of any object code in the Content. Check the Redistributor's license
that was provided with the Content. If no such license exists, contact
the Redistributor. Unless otherwise indicated below, the terms and
conditions of the EPL still apply to any source code in the Content and
such source code may be obtained at link:[https://www.eclipse.org].

== Third Party Content

The Content includes items that have been sourced from third parties as
set out below. If you did not receive this Content directly from the
Eclipse Foundation, the following is provided for informational purposes
only, and you should look to the Redistributor's license for terms and
conditions of use.

=== BCEL v5.1 (Apache-1.1)

This product contains software developed by the Apache Software
Foundation (https://www.apache.org/[https://www.apache.org]).

AspectJ includes a modified version of the Apache Jakarta Byte Code
Engineering Library (BCEL) v5.1. BCEL is available at
https://commons.apache.org/bcel/. Source code for the modified version
of BCEL is available at Eclipse.org in the AspectJ source tree. This
code is made available under the Apache Software License v1.1.
The license is also reproduced here:

[source, text]
....
/* ====================================================================
 * The Apache Software License, Version 1.1
 *
 * Copyright (c) 2001 The Apache Software Foundation.  All rights
 * reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 * 1. Redistributions of source code must retain the above copyright
 *    notice, this list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright
 *    notice, this list of conditions and the following disclaimer in
 *    the documentation and/or other materials provided with the
 *    distribution.
 *
 * 3. The end-user documentation included with the redistribution,
 *    if any, must include the following acknowledgment:
 *       "This product includes software developed by the
 *        Apache Software Foundation (https://www.apache.org/)."
 *    Alternately, this acknowledgment may appear in the software itself,
 *    if and wherever such third-party acknowledgments normally appear.
 *
 * 4. The names "Apache" and "Apache Software Foundation" and
 *    "Apache BCEL" must not be used to endorse or promote products
 *    derived from this software without prior written permission. For
 *    written permission, please contact apache@apache.org.
 *
 * 5. Products derived from this software may not be called "Apache",
 *    "Apache BCEL", nor may "Apache" appear in their name, without
 *    prior written permission of the Apache Software Foundation.
 *
 * THIS SOFTWARE IS PROVIDED ``AS IS'' AND ANY EXPRESSED OR IMPLIED
 * WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 * OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED.  IN NO EVENT SHALL THE APACHE SOFTWARE FOUNDATION OR
 * ITS CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF
 * USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT
 * OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF
 * SUCH DAMAGE.
 * ====================================================================
 *
 * This software consists of voluntary contributions made by many
 * individuals on behalf of the Apache Software Foundation.  For more
 * information on the Apache Software Foundation, please see
 * <https://www.apache.org/>.
 */
....

=== ASM v9.8 (BSD-3-Clause)

AspectJ includes a binary version of ASM v9.8
(https://asm.ow2.io[https://asm.ow2.io]) The
source code for ASM is available from the ObjectWeb download site at
https://gitlab.ow2.org/asm/asm.

The ASM license is available at https://asm.ow2.io/license.html.
The license is also reproduced here:

[source, text]
....
ASM: a very small and fast Java bytecode manipulation framework
Copyright (c) 2000-2011 INRIA, France Telecom
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:
1. Redistributions of source code must retain the above copyright
  notice, this list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright
  notice, this list of conditions and the following disclaimer in the
  documentation and/or other materials provided with the distribution.
3. Neither the name of the copyright holders nor the names of its
  contributors may be used to endorse or promote products derived from
  this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF
THE POSSIBILITY OF SUCH DAMAGE.
....
````

### E007: LICENSE-BSD-3-CLAUSE.txt

Original locations:

- `BOOT-INF/lib/aspectjweaver-1.9.25.1.jar!/licenses/LICENSE-BSD-3-CLAUSE.txt`

````text
ASM: a very small and fast Java bytecode manipulation framework
Copyright (c) 2000-2011 INRIA, France Telecom
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:
1. Redistributions of source code must retain the above copyright
  notice, this list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright
  notice, this list of conditions and the following disclaimer in the
  documentation and/or other materials provided with the distribution.
3. Neither the name of the copyright holders nor the names of its
  contributors may be used to endorse or promote products derived from
  this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF
THE POSSIBILITY OF SUCH DAMAGE.
````

### E008: LICENSE-EPL-2.0.txt

Original locations:

- `BOOT-INF/lib/aspectjweaver-1.9.25.1.jar!/licenses/LICENSE-EPL-2.0.txt`

````text
Eclipse Public License - v 2.0

    THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
    PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
    OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.

1. DEFINITIONS

"Contribution" means:

  a) in the case of the initial Contributor, the initial content
     Distributed under this Agreement, and

  b) in the case of each subsequent Contributor:
     i) changes to the Program, and
     ii) additions to the Program;
  where such changes and/or additions to the Program originate from
  and are Distributed by that particular Contributor. A Contribution
  "originates" from a Contributor if it was added to the Program by
  such Contributor itself or anyone acting on such Contributor's behalf.
  Contributions do not include changes or additions to the Program that
  are not Modified Works.

"Contributor" means any person or entity that Distributes the Program.

"Licensed Patents" mean patent claims licensable by a Contributor which
are necessarily infringed by the use or sale of its Contribution alone
or when combined with the Program.

"Program" means the Contributions Distributed in accordance with this
Agreement.

"Recipient" means anyone who receives the Program under this Agreement
or any Secondary License (as applicable), including Contributors.

"Derivative Works" shall mean any work, whether in Source Code or other
form, that is based on (or derived from) the Program and for which the
editorial revisions, annotations, elaborations, or other modifications
represent, as a whole, an original work of authorship.

"Modified Works" shall mean any work in Source Code or other form that
results from an addition to, deletion from, or modification of the
contents of the Program, including, for purposes of clarity any new file
in Source Code form that contains any contents of the Program. Modified
Works shall not include works that contain only declarations,
interfaces, types, classes, structures, or files of the Program solely
in each case in order to link to, bind by name, or subclass the Program
or Modified Works thereof.

"Distribute" means the acts of a) distributing or b) making available
in any manner that enables the transfer of a copy.

"Source Code" means the form of a Program preferred for making
modifications, including but not limited to software source code,
documentation source, and configuration files.

"Secondary License" means either the GNU General Public License,
Version 2.0, or any later versions of that license, including any
exceptions or additional permissions as identified by the initial
Contributor.

2. GRANT OF RIGHTS

  a) Subject to the terms of this Agreement, each Contributor hereby
  grants Recipient a non-exclusive, worldwide, royalty-free copyright
  license to reproduce, prepare Derivative Works of, publicly display,
  publicly perform, Distribute and sublicense the Contribution of such
  Contributor, if any, and such Derivative Works.

  b) Subject to the terms of this Agreement, each Contributor hereby
  grants Recipient a non-exclusive, worldwide, royalty-free patent
  license under Licensed Patents to make, use, sell, offer to sell,
  import and otherwise transfer the Contribution of such Contributor,
  if any, in Source Code or other form. This patent license shall
  apply to the combination of the Contribution and the Program if, at
  the time the Contribution is added by the Contributor, such addition
  of the Contribution causes such combination to be covered by the
  Licensed Patents. The patent license shall not apply to any other
  combinations which include the Contribution. No hardware per se is
  licensed hereunder.

  c) Recipient understands that although each Contributor grants the
  licenses to its Contributions set forth herein, no assurances are
  provided by any Contributor that the Program does not infringe the
  patent or other intellectual property rights of any other entity.
  Each Contributor disclaims any liability to Recipient for claims
  brought by any other entity based on infringement of intellectual
  property rights or otherwise. As a condition to exercising the
  rights and licenses granted hereunder, each Recipient hereby
  assumes sole responsibility to secure any other intellectual
  property rights needed, if any. For example, if a third party
  patent license is required to allow Recipient to Distribute the
  Program, it is Recipient's responsibility to acquire that license
  before distributing the Program.

  d) Each Contributor represents that to its knowledge it has
  sufficient copyright rights in its Contribution, if any, to grant
  the copyright license set forth in this Agreement.

  e) Notwithstanding the terms of any Secondary License, no
  Contributor makes additional grants to any Recipient (other than
  those set forth in this Agreement) as a result of such Recipient's
  receipt of the Program under the terms of a Secondary License
  (if permitted under the terms of Section 3).

3. REQUIREMENTS

3.1 If a Contributor Distributes the Program in any form, then:

  a) the Program must also be made available as Source Code, in
  accordance with section 3.2, and the Contributor must accompany
  the Program with a statement that the Source Code for the Program
  is available under this Agreement, and informs Recipients how to
  obtain it in a reasonable manner on or through a medium customarily
  used for software exchange; and

  b) the Contributor may Distribute the Program under a license
  different than this Agreement, provided that such license:
     i) effectively disclaims on behalf of all other Contributors all
     warranties and conditions, express and implied, including
     warranties or conditions of title and non-infringement, and
     implied warranties or conditions of merchantability and fitness
     for a particular purpose;

     ii) effectively excludes on behalf of all other Contributors all
     liability for damages, including direct, indirect, special,
     incidental and consequential damages, such as lost profits;

     iii) does not attempt to limit or alter the recipients' rights
     in the Source Code under section 3.2; and

     iv) requires any subsequent distribution of the Program by any
     party to be under a license that satisfies the requirements
     of this section 3.

3.2 When the Program is Distributed as Source Code:

  a) it must be made available under this Agreement, or if the
  Program (i) is combined with other material in a separate file or
  files made available under a Secondary License, and (ii) the initial
  Contributor attached to the Source Code the notice described in
  Exhibit A of this Agreement, then the Program may be made available
  under the terms of such Secondary Licenses, and

  b) a copy of this Agreement must be included with each copy of
  the Program.

3.3 Contributors may not remove or alter any copyright, patent,
trademark, attribution notices, disclaimers of warranty, or limitations
of liability ("notices") contained within the Program from any copy of
the Program which they Distribute, provided that Contributors may add
their own appropriate notices.

4. COMMERCIAL DISTRIBUTION

Commercial distributors of software may accept certain responsibilities
with respect to end users, business partners and the like. While this
license is intended to facilitate the commercial use of the Program,
the Contributor who includes the Program in a commercial product
offering should do so in a manner which does not create potential
liability for other Contributors. Therefore, if a Contributor includes
the Program in a commercial product offering, such Contributor
("Commercial Contributor") hereby agrees to defend and indemnify every
other Contributor ("Indemnified Contributor") against any losses,
damages and costs (collectively "Losses") arising from claims, lawsuits
and other legal actions brought by a third party against the Indemnified
Contributor to the extent caused by the acts or omissions of such
Commercial Contributor in connection with its distribution of the Program
in a commercial product offering. The obligations in this section do not
apply to any claims or Losses relating to any actual or alleged
intellectual property infringement. In order to qualify, an Indemnified
Contributor must: a) promptly notify the Commercial Contributor in
writing of such claim, and b) allow the Commercial Contributor to control,
and cooperate with the Commercial Contributor in, the defense and any
related settlement negotiations. The Indemnified Contributor may
participate in any such claim at its own expense.

For example, a Contributor might include the Program in a commercial
product offering, Product X. That Contributor is then a Commercial
Contributor. If that Commercial Contributor then makes performance
claims, or offers warranties related to Product X, those performance
claims and warranties are such Commercial Contributor's responsibility
alone. Under this section, the Commercial Contributor would have to
defend claims against the other Contributors related to those performance
claims and warranties, and if a court requires any other Contributor to
pay any damages as a result, the Commercial Contributor must pay
those damages.

5. NO WARRANTY

EXCEPT AS EXPRESSLY SET FORTH IN THIS AGREEMENT, AND TO THE EXTENT
PERMITTED BY APPLICABLE LAW, THE PROGRAM IS PROVIDED ON AN "AS IS"
BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, EITHER EXPRESS OR
IMPLIED INCLUDING, WITHOUT LIMITATION, ANY WARRANTIES OR CONDITIONS OF
TITLE, NON-INFRINGEMENT, MERCHANTABILITY OR FITNESS FOR A PARTICULAR
PURPOSE. Each Recipient is solely responsible for determining the
appropriateness of using and distributing the Program and assumes all
risks associated with its exercise of rights under this Agreement,
including but not limited to the risks and costs of program errors,
compliance with applicable laws, damage to or loss of data, programs
or equipment, and unavailability or interruption of operations.

6. DISCLAIMER OF LIABILITY

EXCEPT AS EXPRESSLY SET FORTH IN THIS AGREEMENT, AND TO THE EXTENT
PERMITTED BY APPLICABLE LAW, NEITHER RECIPIENT NOR ANY CONTRIBUTORS
SHALL HAVE ANY LIABILITY FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING WITHOUT LIMITATION LOST
PROFITS), HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OR DISTRIBUTION OF THE PROGRAM OR THE
EXERCISE OF ANY RIGHTS GRANTED HEREUNDER, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGES.

7. GENERAL

If any provision of this Agreement is invalid or unenforceable under
applicable law, it shall not affect the validity or enforceability of
the remainder of the terms of this Agreement, and without further
action by the parties hereto, such provision shall be reformed to the
minimum extent necessary to make such provision valid and enforceable.

If Recipient institutes patent litigation against any entity
(including a cross-claim or counterclaim in a lawsuit) alleging that the
Program itself (excluding combinations of the Program with other software
or hardware) infringes such Recipient's patent(s), then such Recipient's
rights granted under Section 2(b) shall terminate as of the date such
litigation is filed.

All Recipient's rights under this Agreement shall terminate if it
fails to comply with any of the material terms or conditions of this
Agreement and does not cure such failure in a reasonable period of
time after becoming aware of such noncompliance. If all Recipient's
rights under this Agreement terminate, Recipient agrees to cease use
and distribution of the Program as soon as reasonably practicable.
However, Recipient's obligations under this Agreement and any licenses
granted by Recipient relating to the Program shall continue and survive.

Everyone is permitted to copy and distribute copies of this Agreement,
but in order to avoid inconsistency the Agreement is copyrighted and
may only be modified in the following manner. The Agreement Steward
reserves the right to publish new versions (including revisions) of
this Agreement from time to time. No one other than the Agreement
Steward has the right to modify this Agreement. The Eclipse Foundation
is the initial Agreement Steward. The Eclipse Foundation may assign the
responsibility to serve as the Agreement Steward to a suitable separate
entity. Each new version of the Agreement will be given a distinguishing
version number. The Program (including Contributions) may always be
Distributed subject to the version of the Agreement under which it was
received. In addition, after a new version of the Agreement is published,
Contributor may elect to Distribute the Program (including its
Contributions) under the new version.

Except as expressly stated in Sections 2(a) and 2(b) above, Recipient
receives no rights or licenses to the intellectual property of any
Contributor under this Agreement, whether expressly, by implication,
estoppel or otherwise. All rights in the Program not expressly granted
under this Agreement are reserved. Nothing in this Agreement is intended
to be enforceable by any entity that is not a Contributor or Recipient.
No third-party beneficiary rights are created under this Agreement.

Exhibit A - Form of Secondary Licenses Notice

"This Source Code may also be made available under the following
Secondary Licenses when the conditions for such availability set forth
in the Eclipse Public License, v. 2.0 are satisfied: {name license(s),
version(s), and exceptions or additional permissions here}."

  Simply including a copy of this Agreement, including this Exhibit A
  is not sufficient to license the Source Code under Secondary Licenses.

  If it is not possible or desirable to put the notice in a particular
  file, then You may include the notice in a location (such as a LICENSE
  file in a relevant directory) where a recipient would be likely to
  look for such a notice.

  You may add additional accurate notices of copyright ownership.
````

### E009: LICENSE-Apache-1.1.txt

Original locations:

- `BOOT-INF/lib/aspectjweaver-1.9.25.1.jar!/licenses/LICENSE-Apache-1.1.txt`

````text
/* ====================================================================
 * The Apache Software License, Version 1.1
 *
 * Copyright (c) 2001 The Apache Software Foundation.  All rights
 * reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 * 1. Redistributions of source code must retain the above copyright
 *    notice, this list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright
 *    notice, this list of conditions and the following disclaimer in
 *    the documentation and/or other materials provided with the
 *    distribution.
 *
 * 3. The end-user documentation included with the redistribution,
 *    if any, must include the following acknowledgment:
 *       "This product includes software developed by the
 *        Apache Software Foundation (https://www.apache.org/)."
 *    Alternately, this acknowledgment may appear in the software itself,
 *    if and wherever such third-party acknowledgments normally appear.
 *
 * 4. The names "Apache" and "Apache Software Foundation" and
 *    "Apache BCEL" must not be used to endorse or promote products
 *    derived from this software without prior written permission. For
 *    written permission, please contact apache@apache.org.
 *
 * 5. Products derived from this software may not be called "Apache",
 *    "Apache BCEL", nor may "Apache" appear in their name, without
 *    prior written permission of the Apache Software Foundation.
 *
 * THIS SOFTWARE IS PROVIDED ``AS IS'' AND ANY EXPRESSED OR IMPLIED
 * WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 * OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED.  IN NO EVENT SHALL THE APACHE SOFTWARE FOUNDATION OR
 * ITS CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF
 * USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT
 * OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF
 * SUCH DAMAGE.
 * ====================================================================
 *
 * This software consists of voluntary contributions made by many
 * individuals on behalf of the Apache Software Foundation.  For more
 * information on the Apache Software Foundation, please see
 * <https://www.apache.org/>.
 */
````

### E010: LICENSE.txt

Original locations:

- `BOOT-INF/lib/flyway-core-12.4.0.jar!/META-INF/LICENSE.txt`

````text
Copyright (C) Red Gate Software Ltd 2010-2026

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

        http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
````

### E011: LICENSE.txt

Original locations:

- `BOOT-INF/lib/jdom2-2.0.6.1.jar!/META-INF/LICENSE.txt`

````text
/*--

 Copyright (C) 2000-2012 Jason Hunter & Brett McLaughlin.
 All rights reserved.

 Redistribution and use in source and binary forms, with or without
 modification, are permitted provided that the following conditions
 are met:

 1. Redistributions of source code must retain the above copyright
    notice, this list of conditions, and the following disclaimer.

 2. Redistributions in binary form must reproduce the above copyright
    notice, this list of conditions, and the disclaimer that follows
    these conditions in the documentation and/or other materials
    provided with the distribution.

 3. The name "JDOM" must not be used to endorse or promote products
    derived from this software without prior written permission.  For
    written permission, please contact <request_AT_jdom_DOT_org>.

 4. Products derived from this software may not be called "JDOM", nor
    may "JDOM" appear in their name, without prior written permission
    from the JDOM Project Management <request_AT_jdom_DOT_org>.

 In addition, we request (but do not require) that you include in the
 end-user documentation provided with the redistribution and/or in the
 software itself an acknowledgement equivalent to the following:
     "This product includes software developed by the
      JDOM Project (http://www.jdom.org/)."
 Alternatively, the acknowledgment may be graphical using the logos
 available at http://www.jdom.org/images/logos.

 THIS SOFTWARE IS PROVIDED ``AS IS'' AND ANY EXPRESSED OR IMPLIED
 WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 DISCLAIMED.  IN NO EVENT SHALL THE JDOM AUTHORS OR THE PROJECT
 CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF
 USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT
 OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF
 SUCH DAMAGE.

 This software consists of voluntary contributions made by many
 individuals on behalf of the JDOM Project and was originally
 created by Jason Hunter <jhunter_AT_jdom_DOT_org> and
 Brett McLaughlin <brett_AT_jdom_DOT_org>.  For more information
 on the JDOM Project, please see <http://www.jdom.org/>.

 */
````

### E012: NOTICE

Original locations:

- `BOOT-INF/lib/micrometer-registry-prometheus-1.17.1.jar!/META-INF/NOTICE`
- `BOOT-INF/lib/micrometer-jakarta9-1.17.1.jar!/META-INF/NOTICE`
- `BOOT-INF/lib/micrometer-core-1.17.1.jar!/META-INF/NOTICE`
- `BOOT-INF/lib/micrometer-observation-1.17.1.jar!/META-INF/NOTICE`
- `BOOT-INF/lib/micrometer-commons-1.17.1.jar!/META-INF/NOTICE`

````text
Micrometer

Copyright (c) 2017-Present VMware, Inc. All Rights Reserved.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

   https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

-------------------------------------------------------------------------------

This product contains a modified portion of 'io.netty.util.internal.logging',
in the Netty/Common library distributed by The Netty Project:

  * Copyright 2013 The Netty Project
  * License: Apache License v2.0
  * Homepage: https://netty.io

This product contains a modified portion of 'StringUtils.isBlank()',
in the Commons Lang library distributed by The Apache Software Foundation:

  * Copyright 2001-2019 The Apache Software Foundation
  * License: Apache License v2.0
  * Homepage: https://commons.apache.org/proper/commons-lang/

This product contains a modified portion of 'JsonUtf8Writer',
in the Moshi library distributed by Square, Inc:

  * Copyright 2010 Google Inc.
  * License: Apache License v2.0
  * Homepage: https://github.com/square/moshi

This product contains a modified portion of the 'org.springframework.lang'
package in the Spring Framework library, distributed by VMware, Inc:

  * Copyright 2002-2019 the original author or authors.
  * License: Apache License v2.0
  * Homepage: https://spring.io/projects/spring-framework
````

### E013: LICENSE

Original locations:

- `BOOT-INF/lib/postgresql-42.7.14.jar!/META-INF/LICENSE`

````text
Copyright (c) 1997, PostgreSQL Global Development Group
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice,
   this list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.

Additional License files can be found in the 'licenses' folder located in the same directory as the LICENSE file (i.e. this file)

- Software produced outside the ASF which is available under other licenses (not Apache-2.0)

BSD-2-Clause
* com.ongres.scram:scram-client:3.2
* com.ongres.scram:scram-common:3.2
* com.ongres.stringprep:saslprep:2.2
* com.ongres.stringprep:stringprep:2.2
````

### E014: LICENSE

Original locations:

- `BOOT-INF/lib/postgresql-42.7.14.jar!/META-INF/licenses/com.ongres.scram/scram-client-3.2/META-INF/LICENSE`
- `BOOT-INF/lib/postgresql-42.7.14.jar!/META-INF/licenses/com.ongres.scram/scram-common-3.2/META-INF/LICENSE`

````text
Copyright (c) 2017 OnGres, Inc.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
this list of conditions and the following disclaimer in the documentation and/or
other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E015: LICENSE

Original locations:

- `BOOT-INF/lib/postgresql-42.7.14.jar!/META-INF/licenses/com.ongres.stringprep/saslprep-2.2/META-INF/LICENSE`
- `BOOT-INF/lib/postgresql-42.7.14.jar!/META-INF/licenses/com.ongres.stringprep/stringprep-2.2/META-INF/LICENSE`

````text
Copyright (c) 2019 OnGres, Inc.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
this list of conditions and the following disclaimer in the documentation and/or
other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E016: LICENSE

Original locations:

- `BOOT-INF/lib/jackson-dataformat-yaml-3.2.3.jar!/META-INF/LICENSE`

````text
This copy of Jackson JSON processor YAML module is licensed under the
Apache (Software) License, version 2.0 ("the License").
See the License for details about distribution rights, and the
specific rights regarding derivative works.

You may obtain a copy of the License at:

http://www.apache.org/licenses/LICENSE-2.0
````

### E017: NOTICE

Original locations:

- `BOOT-INF/lib/jackson-dataformat-yaml-3.2.3.jar!/META-INF/NOTICE`

````text
# Jackson JSON processor

Jackson is a high-performance, Free/Open Source JSON processing library.
It was originally written by Tatu Saloranta (tatu.saloranta@iki.fi), and has
been in development since 2007.
It is currently developed by a community of developers.

## Copyright

Copyright 2007-, Tatu Saloranta (tatu.saloranta@iki.fi)

## Licensing

Jackson components are licensed under Apache (Software) License, version 2.0,
as per accompanying LICENSE file.

## Credits

A list of contributors may be found from CREDITS file, which is included
in some artifacts (usually source distributions); but is always available
from the source code management (SCM) system project uses.
````

### E018: FastDoubleParser-LICENSE

Original locations:

- `BOOT-INF/lib/jackson-core-3.2.3.jar!/META-INF/FastDoubleParser-LICENSE`

````text
MIT License

Copyright (c) 2024 Werner Randelshofer, Switzerland.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

------
This is a Java port of Daniel Lemire's fast_float project.
This project provides parsers for double, float, BigDecimal and BigInteger values.

## Copyright

Copyright © 2024 Werner Randelshofer, Switzerland.

## Licensing

This code is licensed under MIT License.
https://github.com/wrandelshofer/FastDoubleParser/blob/522be16e145f43308c43b23094e31d5efcaa580e/LICENSE
(The file 'LICENSE' is included in the sources and classes Jar files that are released by this project
- as is required by that license - see FastDoubleParser-LICENSE.)

Some portions of the code have been derived from other projects.
All these projects require that we include a copyright notice, and some require that we also include some text of their
license file.

fast_double_parser, Copyright (c) 2022 Daniel Lemire. Boost Software License.
https://github.com/lemire/fast_double_parser
https://github.com/lemire/fast_double_parser/blob/07d9189a8fb815fe800cb15ca022e7a07093236e/LICENSE.BSL
(The file 'LICENSE.BSL' is included in the sources and classes Jar files that are released by this project
- as is required by that license - see FastDoubleParser-ThirdParty-LICENSE.)

fast_float, Copyright (c) 2021 The fast_float authors. MIT License.
https://github.com/fastfloat/fast_float
https://github.com/fastfloat/fast_float/blob/cc1e01e9eee74128e48d51488a6b1df4a767a810/LICENSE-MIT
(The file 'LICENSE-MIT' is included in the sources and classes Jar files that are released by this project
- as is required by that license - see FastDoubleParser-ThirdParty-LICENSE.)

bigint, Copyright 2020 Tim Buktu. 2-clause BSD License.
https://github.com/tbuktu/bigint/tree/floatfft
https://github.com/tbuktu/bigint/blob/617c8cd8a7c5e4fb4d919c6a4d11e2586107f029/LICENSE
https://github.com/wrandelshofer/FastDoubleParser/blob/39e123b15b71f29a38a087d16a0bc620fc879aa6/bigint-LICENSE
(We only use those portions of the bigint project that can be licensed under 2-clause BSD License.)
(The file 'bigint-LICENSE' is included in the sources and classes Jar files that are released by this project
- as is required by that license - see FastDoubleParser-ThirdParty-LICENSE.)
````

### E019: FastDoubleParser-ThirdParty-LICENSE

Original locations:

- `BOOT-INF/lib/jackson-core-3.2.3.jar!/META-INF/FastDoubleParser-ThirdParty-LICENSE`

````text
# FastDoubleParser

This is a Java port of Daniel Lemire's fast_float project.
This project provides parsers for double, float, BigDecimal and BigInteger values.

Copyright (c) Daniel Lemire

Boost Software License - Version 1.0 - August 17th, 2003

Permission is hereby granted, free of charge, to any person or organization
obtaining a copy of the software and accompanying documentation covered by
this license (the "Software") to use, reproduce, display, distribute,
execute, and transmit the Software, and to prepare derivative works of the
Software, and to permit third-parties to whom the Software is furnished to
do so, all subject to the following:

The copyright notices in the Software and this entire statement, including
the above license grant, this restriction and the following disclaimer,
must be included in all copies of the Software, in whole or in part, and
all derivative works of the Software, unless such copies or derivative
works are solely in the form of machine-executable object code generated by
a source language processor.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE, TITLE AND NON-INFRINGEMENT. IN NO EVENT
SHALL THE COPYRIGHT HOLDERS OR ANYONE DISTRIBUTING THE SOFTWARE BE LIABLE
FOR ANY DAMAGES OR OTHER LIABILITY, WHETHER IN CONTRACT, TORT OR OTHERWISE,
ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.

------
Third-party license for
fast_float, Copyright (c) 2021 The fast_float authors. MIT License.
https://github.com/fastfloat/fast_float
https://github.com/fastfloat/fast_float/blob/35d523195bf7d57aba0e735ad6eba1e6f71ba8d6/LICENSE-MIT

MIT License

Copyright (c) 2021 The fast_float authors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
------
Third-party license for
bigint, Copyright 2020 Tim Buktu. 2-clause BSD License.
https://github.com/tbuktu/bigint/tree/floatfft
https://github.com/tbuktu/bigint/blob/617c8cd8a7c5e4fb4d919c6a4d11e2586107f029/LICENSE
https://github.com/wrandelshofer/FastDoubleParser/blob/39e123b15b71f29a38a087d16a0bc620fc879aa6/bigint-LICENSE
(We only use those portions of the bigint project that can be licensed under 2-clause BSD License.)

2-clause BSD License

Copyright 2022 Tim Buktu

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS “AS IS” AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E020: Schubfach-LICENSE

Original locations:

- `BOOT-INF/lib/jackson-core-3.2.3.jar!/META-INF/Schubfach-LICENSE`

````text
Copyright 2018-2020 Raffaello Giulietti

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
````

### E021: NOTICE

Original locations:

- `BOOT-INF/lib/jackson-core-3.2.3.jar!/META-INF/NOTICE`

````text
# Jackson JSON processor

Jackson is a high-performance, Free/Open Source JSON processing library.
It was originally written by Tatu Saloranta (tatu.saloranta@iki.fi), and has
been in development since 2007.
It is currently developed by a community of developers.

## Copyright

Copyright 2007-, Tatu Saloranta (tatu.saloranta@iki.fi)

## Licensing

Jackson 3.x core and extension components are licensed under Apache License 2.0
To find the details that apply to this artifact see the accompanying LICENSE file.

## Credits

A list of contributors may be found from CREDITS file, which is included
in some artifacts (usually source distributions); but is always available
from the source code management (SCM) system project uses.

## FastDoubleParser

jackson-core bundles a shaded copy of FastDoubleParser <https://github.com/wrandelshofer/FastDoubleParser>.
That code is available under an MIT license <https://github.com/wrandelshofer/FastDoubleParser/blob/main/LICENSE>
under the following copyright.

Copyright © 2023 Werner Randelshofer, Switzerland. MIT License.

See FastDoubleParser-LICENSE and also FastDoubleParser-ThirdParty-LICENSE for details of other source code
included in FastDoubleParser and the licenses and copyrights that apply to that code.

## Schubfach

jackson-core bundles a copy of the Schubfach number writing code <https://github.com/c4f7fcce9cb06515/Schubfach>.
That code is available under an MIT license <https://github.com/c4f7fcce9cb06515/Schubfach/blob/master/todec/LICENSE>
under the following copyright.

Copyright 2018-2020 Raffaello Giulietti

See Schubfach-LICENSE.
````

### E022: NOTICE

Original locations:

- `BOOT-INF/lib/jackson-databind-3.2.3.jar!/META-INF/NOTICE`

````text
# Jackson JSON processor

Jackson is a high-performance, Free/Open Source JSON processing library.
It was originally written by Tatu Saloranta (tatu.saloranta@iki.fi), and has
been in development since 2007.
It is currently developed by a community of developers.

## Copyright

Copyright 2007-, Tatu Saloranta (tatu.saloranta@iki.fi)

## Licensing

Jackson 3.x core and extension components are licensed under Apache License 2.0
To find the details that apply to this artifact see the accompanying LICENSE file.

## Credits

A list of contributors may be found from CREDITS file, which is included
in some artifacts (usually source distributions); but is always available
from the source code management (SCM) system project uses.
````

### E023: NOTICE

Original locations:

- `BOOT-INF/lib/context-propagation-1.2.1.jar!/META-INF/NOTICE`

````text
Micrometer Context Propagation

Copyright (c) 2017-Present VMware, Inc. All Rights Reserved.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

   https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

-------------------------------------------------------------------------------

This product contains a modified portion of 'io.netty.util.internal.logging',
in the Netty/Common library distributed by The Netty Project:

  * Copyright 2013 The Netty Project
  * License: Apache License v2.0
  * Homepage: https://netty.io

This product contains a modified portion of 'StringUtils.isBlank()',
in the Commons Lang library distributed by The Apache Software Foundation:

  * Copyright 2001-2019 The Apache Software Foundation
  * License: Apache License v2.0
  * Homepage: https://commons.apache.org/proper/commons-lang/

This product contains a modified portion of 'JsonUtf8Writer',
in the Moshi library distributed by Square, Inc:

  * Copyright 2010 Google Inc.
  * License: Apache License v2.0
  * Homepage: https://github.com/square/moshi

This product contains a modified portion of the 'org.springframework.lang'
package in the Spring Framework library, distributed by VMware, Inc:

  * Copyright 2002-2019 the original author or authors.
  * License: Apache License v2.0
  * Homepage: https://spring.io/projects/spring-framework
````

### E024: NOTICE

Original locations:

- `BOOT-INF/lib/jackson-annotations-2.22.jar!/META-INF/NOTICE`

````text
# Jackson JSON processor

Jackson is a high-performance, Free/Open Source JSON processing library.
It was originally written by Tatu Saloranta (tatu.saloranta@iki.fi), and has
been in development since 2007.
It is currently developed by a community of developers.

## Copyright

Copyright 2007-, Tatu Saloranta (tatu.saloranta@iki.fi)

## Licensing

Jackson 2.x core and extension components are licensed under Apache License 2.0
To find the details that apply to this artifact see the accompanying LICENSE file.

## Credits

A list of contributors may be found from CREDITS(-2.x) file, which is included
in some artifacts (usually source distributions); but is always available
from the source code management (SCM) system project uses.
````

### E025: LICENSE.md

Original locations:

- `BOOT-INF/lib/jakarta.annotation-api-3.0.0.jar!/META-INF/LICENSE.md`

````text
# Eclipse Public License - v 2.0

        THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
        PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
        OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.

    1. DEFINITIONS

    "Contribution" means:

      a) in the case of the initial Contributor, the initial content
         Distributed under this Agreement, and

      b) in the case of each subsequent Contributor:
         i) changes to the Program, and
         ii) additions to the Program;
      where such changes and/or additions to the Program originate from
      and are Distributed by that particular Contributor. A Contribution
      "originates" from a Contributor if it was added to the Program by
      such Contributor itself or anyone acting on such Contributor's behalf.
      Contributions do not include changes or additions to the Program that
      are not Modified Works.

    "Contributor" means any person or entity that Distributes the Program.

    "Licensed Patents" mean patent claims licensable by a Contributor which
    are necessarily infringed by the use or sale of its Contribution alone
    or when combined with the Program.

    "Program" means the Contributions Distributed in accordance with this
    Agreement.

    "Recipient" means anyone who receives the Program under this Agreement
    or any Secondary License (as applicable), including Contributors.

    "Derivative Works" shall mean any work, whether in Source Code or other
    form, that is based on (or derived from) the Program and for which the
    editorial revisions, annotations, elaborations, or other modifications
    represent, as a whole, an original work of authorship.

    "Modified Works" shall mean any work in Source Code or other form that
    results from an addition to, deletion from, or modification of the
    contents of the Program, including, for purposes of clarity any new file
    in Source Code form that contains any contents of the Program. Modified
    Works shall not include works that contain only declarations,
    interfaces, types, classes, structures, or files of the Program solely
    in each case in order to link to, bind by name, or subclass the Program
    or Modified Works thereof.

    "Distribute" means the acts of a) distributing or b) making available
    in any manner that enables the transfer of a copy.

    "Source Code" means the form of a Program preferred for making
    modifications, including but not limited to software source code,
    documentation source, and configuration files.

    "Secondary License" means either the GNU General Public License,
    Version 2.0, or any later versions of that license, including any
    exceptions or additional permissions as identified by the initial
    Contributor.

    2. GRANT OF RIGHTS

      a) Subject to the terms of this Agreement, each Contributor hereby
      grants Recipient a non-exclusive, worldwide, royalty-free copyright
      license to reproduce, prepare Derivative Works of, publicly display,
      publicly perform, Distribute and sublicense the Contribution of such
      Contributor, if any, and such Derivative Works.

      b) Subject to the terms of this Agreement, each Contributor hereby
      grants Recipient a non-exclusive, worldwide, royalty-free patent
      license under Licensed Patents to make, use, sell, offer to sell,
      import and otherwise transfer the Contribution of such Contributor,
      if any, in Source Code or other form. This patent license shall
      apply to the combination of the Contribution and the Program if, at
      the time the Contribution is added by the Contributor, such addition
      of the Contribution causes such combination to be covered by the
      Licensed Patents. The patent license shall not apply to any other
      combinations which include the Contribution. No hardware per se is
      licensed hereunder.

      c) Recipient understands that although each Contributor grants the
      licenses to its Contributions set forth herein, no assurances are
      provided by any Contributor that the Program does not infringe the
      patent or other intellectual property rights of any other entity.
      Each Contributor disclaims any liability to Recipient for claims
      brought by any other entity based on infringement of intellectual
      property rights or otherwise. As a condition to exercising the
      rights and licenses granted hereunder, each Recipient hereby
      assumes sole responsibility to secure any other intellectual
      property rights needed, if any. For example, if a third party
      patent license is required to allow Recipient to Distribute the
      Program, it is Recipient's responsibility to acquire that license
      before distributing the Program.

      d) Each Contributor represents that to its knowledge it has
      sufficient copyright rights in its Contribution, if any, to grant
      the copyright license set forth in this Agreement.

      e) Notwithstanding the terms of any Secondary License, no
      Contributor makes additional grants to any Recipient (other than
      those set forth in this Agreement) as a result of such Recipient's
      receipt of the Program under the terms of a Secondary License
      (if permitted under the terms of Section 3).

    3. REQUIREMENTS

    3.1 If a Contributor Distributes the Program in any form, then:

      a) the Program must also be made available as Source Code, in
      accordance with section 3.2, and the Contributor must accompany
      the Program with a statement that the Source Code for the Program
      is available under this Agreement, and informs Recipients how to
      obtain it in a reasonable manner on or through a medium customarily
      used for software exchange; and

      b) the Contributor may Distribute the Program under a license
      different than this Agreement, provided that such license:
         i) effectively disclaims on behalf of all other Contributors all
         warranties and conditions, express and implied, including
         warranties or conditions of title and non-infringement, and
         implied warranties or conditions of merchantability and fitness
         for a particular purpose;

         ii) effectively excludes on behalf of all other Contributors all
         liability for damages, including direct, indirect, special,
         incidental and consequential damages, such as lost profits;

         iii) does not attempt to limit or alter the recipients' rights
         in the Source Code under section 3.2; and

         iv) requires any subsequent distribution of the Program by any
         party to be under a license that satisfies the requirements
         of this section 3.

    3.2 When the Program is Distributed as Source Code:

      a) it must be made available under this Agreement, or if the
      Program (i) is combined with other material in a separate file or
      files made available under a Secondary License, and (ii) the initial
      Contributor attached to the Source Code the notice described in
      Exhibit A of this Agreement, then the Program may be made available
      under the terms of such Secondary Licenses, and

      b) a copy of this Agreement must be included with each copy of
      the Program.

    3.3 Contributors may not remove or alter any copyright, patent,
    trademark, attribution notices, disclaimers of warranty, or limitations
    of liability ("notices") contained within the Program from any copy of
    the Program which they Distribute, provided that Contributors may add
    their own appropriate notices.

    4. COMMERCIAL DISTRIBUTION

    Commercial distributors of software may accept certain responsibilities
    with respect to end users, business partners and the like. While this
    license is intended to facilitate the commercial use of the Program,
    the Contributor who includes the Program in a commercial product
    offering should do so in a manner which does not create potential
    liability for other Contributors. Therefore, if a Contributor includes
    the Program in a commercial product offering, such Contributor
    ("Commercial Contributor") hereby agrees to defend and indemnify every
    other Contributor ("Indemnified Contributor") against any losses,
    damages and costs (collectively "Losses") arising from claims, lawsuits
    and other legal actions brought by a third party against the Indemnified
    Contributor to the extent caused by the acts or omissions of such
    Commercial Contributor in connection with its distribution of the Program
    in a commercial product offering. The obligations in this section do not
    apply to any claims or Losses relating to any actual or alleged
    intellectual property infringement. In order to qualify, an Indemnified
    Contributor must: a) promptly notify the Commercial Contributor in
    writing of such claim, and b) allow the Commercial Contributor to control,
    and cooperate with the Commercial Contributor in, the defense and any
    related settlement negotiations. The Indemnified Contributor may
    participate in any such claim at its own expense.

    For example, a Contributor might include the Program in a commercial
    product offering, Product X. That Contributor is then a Commercial
    Contributor. If that Commercial Contributor then makes performance
    claims, or offers warranties related to Product X, those performance
    claims and warranties are such Commercial Contributor's responsibility
    alone. Under this section, the Commercial Contributor would have to
    defend claims against the other Contributors related to those performance
    claims and warranties, and if a court requires any other Contributor to
    pay any damages as a result, the Commercial Contributor must pay
    those damages.

    5. NO WARRANTY

    EXCEPT AS EXPRESSLY SET FORTH IN THIS AGREEMENT, AND TO THE EXTENT
    PERMITTED BY APPLICABLE LAW, THE PROGRAM IS PROVIDED ON AN "AS IS"
    BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, EITHER EXPRESS OR
    IMPLIED INCLUDING, WITHOUT LIMITATION, ANY WARRANTIES OR CONDITIONS OF
    TITLE, NON-INFRINGEMENT, MERCHANTABILITY OR FITNESS FOR A PARTICULAR
    PURPOSE. Each Recipient is solely responsible for determining the
    appropriateness of using and distributing the Program and assumes all
    risks associated with its exercise of rights under this Agreement,
    including but not limited to the risks and costs of program errors,
    compliance with applicable laws, damage to or loss of data, programs
    or equipment, and unavailability or interruption of operations.

    6. DISCLAIMER OF LIABILITY

    EXCEPT AS EXPRESSLY SET FORTH IN THIS AGREEMENT, AND TO THE EXTENT
    PERMITTED BY APPLICABLE LAW, NEITHER RECIPIENT NOR ANY CONTRIBUTORS
    SHALL HAVE ANY LIABILITY FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
    EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING WITHOUT LIMITATION LOST
    PROFITS), HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
    CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
    ARISING IN ANY WAY OUT OF THE USE OR DISTRIBUTION OF THE PROGRAM OR THE
    EXERCISE OF ANY RIGHTS GRANTED HEREUNDER, EVEN IF ADVISED OF THE
    POSSIBILITY OF SUCH DAMAGES.

    7. GENERAL

    If any provision of this Agreement is invalid or unenforceable under
    applicable law, it shall not affect the validity or enforceability of
    the remainder of the terms of this Agreement, and without further
    action by the parties hereto, such provision shall be reformed to the
    minimum extent necessary to make such provision valid and enforceable.

    If Recipient institutes patent litigation against any entity
    (including a cross-claim or counterclaim in a lawsuit) alleging that the
    Program itself (excluding combinations of the Program with other software
    or hardware) infringes such Recipient's patent(s), then such Recipient's
    rights granted under Section 2(b) shall terminate as of the date such
    litigation is filed.

    All Recipient's rights under this Agreement shall terminate if it
    fails to comply with any of the material terms or conditions of this
    Agreement and does not cure such failure in a reasonable period of
    time after becoming aware of such noncompliance. If all Recipient's
    rights under this Agreement terminate, Recipient agrees to cease use
    and distribution of the Program as soon as reasonably practicable.
    However, Recipient's obligations under this Agreement and any licenses
    granted by Recipient relating to the Program shall continue and survive.

    Everyone is permitted to copy and distribute copies of this Agreement,
    but in order to avoid inconsistency the Agreement is copyrighted and
    may only be modified in the following manner. The Agreement Steward
    reserves the right to publish new versions (including revisions) of
    this Agreement from time to time. No one other than the Agreement
    Steward has the right to modify this Agreement. The Eclipse Foundation
    is the initial Agreement Steward. The Eclipse Foundation may assign the
    responsibility to serve as the Agreement Steward to a suitable separate
    entity. Each new version of the Agreement will be given a distinguishing
    version number. The Program (including Contributions) may always be
    Distributed subject to the version of the Agreement under which it was
    received. In addition, after a new version of the Agreement is published,
    Contributor may elect to Distribute the Program (including its
    Contributions) under the new version.

    Except as expressly stated in Sections 2(a) and 2(b) above, Recipient
    receives no rights or licenses to the intellectual property of any
    Contributor under this Agreement, whether expressly, by implication,
    estoppel or otherwise. All rights in the Program not expressly granted
    under this Agreement are reserved. Nothing in this Agreement is intended
    to be enforceable by any entity that is not a Contributor or Recipient.
    No third-party beneficiary rights are created under this Agreement.

    Exhibit A - Form of Secondary Licenses Notice

    "This Source Code may also be made available under the following
    Secondary Licenses when the conditions for such availability set forth
    in the Eclipse Public License, v. 2.0 are satisfied: {name license(s),
    version(s), and exceptions or additional permissions here}."

      Simply including a copy of this Agreement, including this Exhibit A
      is not sufficient to license the Source Code under Secondary Licenses.

      If it is not possible or desirable to put the notice in a particular
      file, then You may include the notice in a location (such as a LICENSE
      file in a relevant directory) where a recipient would be likely to
      look for such a notice.

      You may add additional accurate notices of copyright ownership.

---

##    The GNU General Public License (GPL) Version 2, June 1991

    Copyright (C) 1989, 1991 Free Software Foundation, Inc.
    51 Franklin Street, Fifth Floor
    Boston, MA 02110-1335
    USA

    Everyone is permitted to copy and distribute verbatim copies
    of this license document, but changing it is not allowed.

    Preamble

    The licenses for most software are designed to take away your freedom to
    share and change it. By contrast, the GNU General Public License is
    intended to guarantee your freedom to share and change free software--to
    make sure the software is free for all its users. This General Public
    License applies to most of the Free Software Foundation's software and
    to any other program whose authors commit to using it. (Some other Free
    Software Foundation software is covered by the GNU Library General
    Public License instead.) You can apply it to your programs, too.

    When we speak of free software, we are referring to freedom, not price.
    Our General Public Licenses are designed to make sure that you have the
    freedom to distribute copies of free software (and charge for this
    service if you wish), that you receive source code or can get it if you
    want it, that you can change the software or use pieces of it in new
    free programs; and that you know you can do these things.

    To protect your rights, we need to make restrictions that forbid anyone
    to deny you these rights or to ask you to surrender the rights. These
    restrictions translate to certain responsibilities for you if you
    distribute copies of the software, or if you modify it.

    For example, if you distribute copies of such a program, whether gratis
    or for a fee, you must give the recipients all the rights that you have.
    You must make sure that they, too, receive or can get the source code.
    And you must show them these terms so they know their rights.

    We protect your rights with two steps: (1) copyright the software, and
    (2) offer you this license which gives you legal permission to copy,
    distribute and/or modify the software.

    Also, for each author's protection and ours, we want to make certain
    that everyone understands that there is no warranty for this free
    software. If the software is modified by someone else and passed on, we
    want its recipients to know that what they have is not the original, so
    that any problems introduced by others will not reflect on the original
    authors' reputations.

    Finally, any free program is threatened constantly by software patents.
    We wish to avoid the danger that redistributors of a free program will
    individually obtain patent licenses, in effect making the program
    proprietary. To prevent this, we have made it clear that any patent must
    be licensed for everyone's free use or not licensed at all.

    The precise terms and conditions for copying, distribution and
    modification follow.

    TERMS AND CONDITIONS FOR COPYING, DISTRIBUTION AND MODIFICATION

    0. This License applies to any program or other work which contains a
    notice placed by the copyright holder saying it may be distributed under
    the terms of this General Public License. The "Program", below, refers
    to any such program or work, and a "work based on the Program" means
    either the Program or any derivative work under copyright law: that is
    to say, a work containing the Program or a portion of it, either
    verbatim or with modifications and/or translated into another language.
    (Hereinafter, translation is included without limitation in the term
    "modification".) Each licensee is addressed as "you".

    Activities other than copying, distribution and modification are not
    covered by this License; they are outside its scope. The act of running
    the Program is not restricted, and the output from the Program is
    covered only if its contents constitute a work based on the Program
    (independent of having been made by running the Program). Whether that
    is true depends on what the Program does.

    1. You may copy and distribute verbatim copies of the Program's source
    code as you receive it, in any medium, provided that you conspicuously
    and appropriately publish on each copy an appropriate copyright notice
    and disclaimer of warranty; keep intact all the notices that refer to
    this License and to the absence of any warranty; and give any other
    recipients of the Program a copy of this License along with the Program.

    You may charge a fee for the physical act of transferring a copy, and
    you may at your option offer warranty protection in exchange for a fee.

    2. You may modify your copy or copies of the Program or any portion of
    it, thus forming a work based on the Program, and copy and distribute
    such modifications or work under the terms of Section 1 above, provided
    that you also meet all of these conditions:

        a) You must cause the modified files to carry prominent notices
        stating that you changed the files and the date of any change.

        b) You must cause any work that you distribute or publish, that in
        whole or in part contains or is derived from the Program or any part
        thereof, to be licensed as a whole at no charge to all third parties
        under the terms of this License.

        c) If the modified program normally reads commands interactively
        when run, you must cause it, when started running for such
        interactive use in the most ordinary way, to print or display an
        announcement including an appropriate copyright notice and a notice
        that there is no warranty (or else, saying that you provide a
        warranty) and that users may redistribute the program under these
        conditions, and telling the user how to view a copy of this License.
        (Exception: if the Program itself is interactive but does not
        normally print such an announcement, your work based on the Program
        is not required to print an announcement.)

    These requirements apply to the modified work as a whole. If
    identifiable sections of that work are not derived from the Program, and
    can be reasonably considered independent and separate works in
    themselves, then this License, and its terms, do not apply to those
    sections when you distribute them as separate works. But when you
    distribute the same sections as part of a whole which is a work based on
    the Program, the distribution of the whole must be on the terms of this
    License, whose permissions for other licensees extend to the entire
    whole, and thus to each and every part regardless of who wrote it.

    Thus, it is not the intent of this section to claim rights or contest
    your rights to work written entirely by you; rather, the intent is to
    exercise the right to control the distribution of derivative or
    collective works based on the Program.

    In addition, mere aggregation of another work not based on the Program
    with the Program (or with a work based on the Program) on a volume of a
    storage or distribution medium does not bring the other work under the
    scope of this License.

    3. You may copy and distribute the Program (or a work based on it,
    under Section 2) in object code or executable form under the terms of
    Sections 1 and 2 above provided that you also do one of the following:

        a) Accompany it with the complete corresponding machine-readable
        source code, which must be distributed under the terms of Sections 1
        and 2 above on a medium customarily used for software interchange; or,

        b) Accompany it with a written offer, valid for at least three
        years, to give any third party, for a charge no more than your cost
        of physically performing source distribution, a complete
        machine-readable copy of the corresponding source code, to be
        distributed under the terms of Sections 1 and 2 above on a medium
        customarily used for software interchange; or,

        c) Accompany it with the information you received as to the offer to
        distribute corresponding source code. (This alternative is allowed
        only for noncommercial distribution and only if you received the
        program in object code or executable form with such an offer, in
        accord with Subsection b above.)

    The source code for a work means the preferred form of the work for
    making modifications to it. For an executable work, complete source code
    means all the source code for all modules it contains, plus any
    associated interface definition files, plus the scripts used to control
    compilation and installation of the executable. However, as a special
    exception, the source code distributed need not include anything that is
    normally distributed (in either source or binary form) with the major
    components (compiler, kernel, and so on) of the operating system on
    which the executable runs, unless that component itself accompanies the
    executable.

    If distribution of executable or object code is made by offering access
    to copy from a designated place, then offering equivalent access to copy
    the source code from the same place counts as distribution of the source
    code, even though third parties are not compelled to copy the source
    along with the object code.

    4. You may not copy, modify, sublicense, or distribute the Program
    except as expressly provided under this License. Any attempt otherwise
    to copy, modify, sublicense or distribute the Program is void, and will
    automatically terminate your rights under this License. However, parties
    who have received copies, or rights, from you under this License will
    not have their licenses terminated so long as such parties remain in
    full compliance.

    5. You are not required to accept this License, since you have not
    signed it. However, nothing else grants you permission to modify or
    distribute the Program or its derivative works. These actions are
    prohibited by law if you do not accept this License. Therefore, by
    modifying or distributing the Program (or any work based on the
    Program), you indicate your acceptance of this License to do so, and all
    its terms and conditions for copying, distributing or modifying the
    Program or works based on it.

    6. Each time you redistribute the Program (or any work based on the
    Program), the recipient automatically receives a license from the
    original licensor to copy, distribute or modify the Program subject to
    these terms and conditions. You may not impose any further restrictions
    on the recipients' exercise of the rights granted herein. You are not
    responsible for enforcing compliance by third parties to this License.

    7. If, as a consequence of a court judgment or allegation of patent
    infringement or for any other reason (not limited to patent issues),
    conditions are imposed on you (whether by court order, agreement or
    otherwise) that contradict the conditions of this License, they do not
    excuse you from the conditions of this License. If you cannot distribute
    so as to satisfy simultaneously your obligations under this License and
    any other pertinent obligations, then as a consequence you may not
    distribute the Program at all. For example, if a patent license would
    not permit royalty-free redistribution of the Program by all those who
    receive copies directly or indirectly through you, then the only way you
    could satisfy both it and this License would be to refrain entirely from
    distribution of the Program.

    If any portion of this section is held invalid or unenforceable under
    any particular circumstance, the balance of the section is intended to
    apply and the section as a whole is intended to apply in other
    circumstances.

    It is not the purpose of this section to induce you to infringe any
    patents or other property right claims or to contest validity of any
    such claims; this section has the sole purpose of protecting the
    integrity of the free software distribution system, which is implemented
    by public license practices. Many people have made generous
    contributions to the wide range of software distributed through that
    system in reliance on consistent application of that system; it is up to
    the author/donor to decide if he or she is willing to distribute
    software through any other system and a licensee cannot impose that choice.

    This section is intended to make thoroughly clear what is believed to be
    a consequence of the rest of this License.

    8. If the distribution and/or use of the Program is restricted in
    certain countries either by patents or by copyrighted interfaces, the
    original copyright holder who places the Program under this License may
    add an explicit geographical distribution limitation excluding those
    countries, so that distribution is permitted only in or among countries
    not thus excluded. In such case, this License incorporates the
    limitation as if written in the body of this License.

    9. The Free Software Foundation may publish revised and/or new
    versions of the General Public License from time to time. Such new
    versions will be similar in spirit to the present version, but may
    differ in detail to address new problems or concerns.

    Each version is given a distinguishing version number. If the Program
    specifies a version number of this License which applies to it and "any
    later version", you have the option of following the terms and
    conditions either of that version or of any later version published by
    the Free Software Foundation. If the Program does not specify a version
    number of this License, you may choose any version ever published by the
    Free Software Foundation.

    10. If you wish to incorporate parts of the Program into other free
    programs whose distribution conditions are different, write to the
    author to ask for permission. For software which is copyrighted by the
    Free Software Foundation, write to the Free Software Foundation; we
    sometimes make exceptions for this. Our decision will be guided by the
    two goals of preserving the free status of all derivatives of our free
    software and of promoting the sharing and reuse of software generally.

    NO WARRANTY

    11. BECAUSE THE PROGRAM IS LICENSED FREE OF CHARGE, THERE IS NO
    WARRANTY FOR THE PROGRAM, TO THE EXTENT PERMITTED BY APPLICABLE LAW.
    EXCEPT WHEN OTHERWISE STATED IN WRITING THE COPYRIGHT HOLDERS AND/OR
    OTHER PARTIES PROVIDE THE PROGRAM "AS IS" WITHOUT WARRANTY OF ANY KIND,
    EITHER EXPRESSED OR IMPLIED, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
    WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE. THE
    ENTIRE RISK AS TO THE QUALITY AND PERFORMANCE OF THE PROGRAM IS WITH
    YOU. SHOULD THE PROGRAM PROVE DEFECTIVE, YOU ASSUME THE COST OF ALL
    NECESSARY SERVICING, REPAIR OR CORRECTION.

    12. IN NO EVENT UNLESS REQUIRED BY APPLICABLE LAW OR AGREED TO IN
    WRITING WILL ANY COPYRIGHT HOLDER, OR ANY OTHER PARTY WHO MAY MODIFY
    AND/OR REDISTRIBUTE THE PROGRAM AS PERMITTED ABOVE, BE LIABLE TO YOU FOR
    DAMAGES, INCLUDING ANY GENERAL, SPECIAL, INCIDENTAL OR CONSEQUENTIAL
    DAMAGES ARISING OUT OF THE USE OR INABILITY TO USE THE PROGRAM
    (INCLUDING BUT NOT LIMITED TO LOSS OF DATA OR DATA BEING RENDERED
    INACCURATE OR LOSSES SUSTAINED BY YOU OR THIRD PARTIES OR A FAILURE OF
    THE PROGRAM TO OPERATE WITH ANY OTHER PROGRAMS), EVEN IF SUCH HOLDER OR
    OTHER PARTY HAS BEEN ADVISED OF THE POSSIBILITY OF SUCH DAMAGES.

    END OF TERMS AND CONDITIONS

    How to Apply These Terms to Your New Programs

    If you develop a new program, and you want it to be of the greatest
    possible use to the public, the best way to achieve this is to make it
    free software which everyone can redistribute and change under these terms.

    To do so, attach the following notices to the program. It is safest to
    attach them to the start of each source file to most effectively convey
    the exclusion of warranty; and each file should have at least the
    "copyright" line and a pointer to where the full notice is found.

        One line to give the program's name and a brief idea of what it does.
        Copyright (C) <year> <name of author>

        This program is free software; you can redistribute it and/or modify
        it under the terms of the GNU General Public License as published by
        the Free Software Foundation; either version 2 of the License, or
        (at your option) any later version.

        This program is distributed in the hope that it will be useful, but
        WITHOUT ANY WARRANTY; without even the implied warranty of
        MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
        General Public License for more details.

        You should have received a copy of the GNU General Public License
        along with this program; if not, write to the Free Software
        Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1335 USA

    Also add information on how to contact you by electronic and paper mail.

    If the program is interactive, make it output a short notice like this
    when it starts in an interactive mode:

        Gnomovision version 69, Copyright (C) year name of author
        Gnomovision comes with ABSOLUTELY NO WARRANTY; for details type
        `show w'. This is free software, and you are welcome to redistribute
        it under certain conditions; type `show c' for details.

    The hypothetical commands `show w' and `show c' should show the
    appropriate parts of the General Public License. Of course, the commands
    you use may be called something other than `show w' and `show c'; they
    could even be mouse-clicks or menu items--whatever suits your program.

    You should also get your employer (if you work as a programmer) or your
    school, if any, to sign a "copyright disclaimer" for the program, if
    necessary. Here is a sample; alter the names:

        Yoyodyne, Inc., hereby disclaims all copyright interest in the
        program `Gnomovision' (which makes passes at compilers) written by
        James Hacker.

        signature of Ty Coon, 1 April 1989
        Ty Coon, President of Vice

    This General Public License does not permit incorporating your program
    into proprietary programs. If your program is a subroutine library, you
    may consider it more useful to permit linking proprietary applications
    with the library. If this is what you want to do, use the GNU Library
    General Public License instead of this License.

---

## CLASSPATH EXCEPTION

    Linking this library statically or dynamically with other modules is
    making a combined work based on this library.  Thus, the terms and
    conditions of the GNU General Public License version 2 cover the whole
    combination.

    As a special exception, the copyright holders of this library give you
    permission to link this library with independent modules to produce an
    executable, regardless of the license terms of these independent
    modules, and to copy and distribute the resulting executable under
    terms of your choice, provided that you also meet, for each linked
    independent module, the terms and conditions of the license of that
    module.  An independent module is a module which is not derived from or
    based on this library.  If you modify this library, you may extend this
    exception to your version of the library, but you are not obligated to
    do so.  If you do not wish to do so, delete this exception statement
    from your version.
````

### E026: NOTICE.md

Original locations:

- `BOOT-INF/lib/jakarta.annotation-api-3.0.0.jar!/META-INF/NOTICE.md`

````text
# Notices for Jakarta Annotations

This content is produced and maintained by the Jakarta Annotations project.

* Project home: https://projects.eclipse.org/projects/ee4j.ca

## Trademarks

Jakarta Annotations™ is a trademark of the Eclipse Foundation.

## Copyright

All content is the property of the respective authors or their employers. For
more information regarding authorship of content, please consult the listed
source code repository logs.

## Declared Project Licenses

This program and the accompanying materials are made available under the terms
of the Eclipse Public License v. 2.0 which is available at
https://www.eclipse.org/legal/epl-2.0. This Source Code may also be made
available under the following Secondary Licenses when the conditions for such
availability set forth in the Eclipse Public License v. 2.0 are satisfied:
GPL-2.0 with Classpath-exception-2.0 which is available at
https://openjdk.java.net/legal/gplv2+ce.html.

SPDX-License-Identifier: EPL-2.0 OR GPL-2.0-only with Classpath-exception-2.0

## Source Code

The project maintains the following source code repositories:

* https://github.com/jakartaee/common-annotations-api

## Cryptography

Content may contain encryption software. The country in which you are currently
may have restrictions on the import, possession, and use, and/or re-export to
another country, of encryption software. BEFORE using any encryption software,
please check the country's laws, regulations and policies concerning the import,
possession, or use, and re-export of encryption software, to see if this is
permitted.
````

### E027: NOTICE

Original locations:

- `BOOT-INF/lib/tomcat-embed-el-11.0.24.jar!/META-INF/NOTICE`

````text
Apache Tomcat
Copyright 1999-2026 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).
````

### E028: LICENSE.txt

Original locations:

- `BOOT-INF/lib/commons-logging-1.3.6.jar!/META-INF/LICENSE.txt`

````text
Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright [yyyy] [name of copyright owner]

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       https://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
````

### E029: NOTICE.txt

Original locations:

- `BOOT-INF/lib/commons-logging-1.3.6.jar!/META-INF/NOTICE.txt`

````text
Apache Commons Logging
Copyright 2001-2026 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (https://www.apache.org/).
````

### E030: LICENSE.txt

Original locations:

- `BOOT-INF/lib/HdrHistogram-2.2.2.jar!/META-INF/LICENSE.txt`

````text
The code in this repository code was Written by Gil Tene, Michael Barker,
and Matt Warren, and released to the public domain, as explained at
http://creativecommons.org/publicdomain/zero/1.0/

For users of this code who wish to consume it under the "BSD" license
rather than under the public domain or CC0 contribution text mentioned
above, the code found under this directory is *also* provided under the
following license (commonly referred to as the BSD 2-Clause License). This
license does not detract from the above stated release of the code into
the public domain, and simply represents an additional license granted by
the Author.

-----------------------------------------------------------------------------
** Beginning of "BSD 2-Clause License" text. **

 Copyright (c) 2012, 2013, 2014, 2015, 2016 Gil Tene
 Copyright (c) 2014 Michael Barker
 Copyright (c) 2014 Matt Warren
 All rights reserved.

 Redistribution and use in source and binary forms, with or without
 modification, are permitted provided that the following conditions are met:

 1. Redistributions of source code must retain the above copyright notice,
    this list of conditions and the following disclaimer.

 2. Redistributions in binary form must reproduce the above copyright notice,
    this list of conditions and the following disclaimer in the documentation
    and/or other materials provided with the distribution.

 THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE
 LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF
 THE POSSIBILITY OF SUCH DAMAGE.
````

### E031: LICENSE

Original locations:

- `BOOT-INF/lib/swagger-annotations-jakarta-2.2.38.jar!/META-INF/LICENSE`

````text
Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright (c) 2015. SmartBear Software Inc.

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
````

### E032: NOTICE

Original locations:

- `BOOT-INF/lib/swagger-annotations-jakarta-2.2.38.jar!/META-INF/NOTICE`

````text
Swagger Core - swagger-annotations
Copyright (c) 2015. SmartBear Software Inc.
Swagger Core - swagger-annotations  is licensed under Apache 2.0 license.
Copy of the Apache 2.0 license can be found in `LICENSE` file.
````

### E033: NOTICE

Original locations:

- `BOOT-INF/lib/log4j-to-slf4j-2.25.5.jar!/META-INF/NOTICE`

````text
Log4j API to SLF4J Adapter
Copyright 1999-2026 The Apache Software Foundation


This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).
````

### E034: LICENSE.txt

Original locations:

- `BOOT-INF/lib/jul-to-slf4j-2.0.18.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/slf4j-api-2.0.18.jar!/META-INF/LICENSE.txt`

````text
Copyright (c) 2004-2022 QOS.ch Sarl (Switzerland)
All rights reserved.

Permission is hereby granted, free  of charge, to any person obtaining
a  copy  of this  software  and  associated  documentation files  (the
"Software"), to  deal in  the Software without  restriction, including
without limitation  the rights to  use, copy, modify,  merge, publish,
distribute,  sublicense, and/or sell  copies of  the Software,  and to
permit persons to whom the Software  is furnished to do so, subject to
the following conditions:

The  above  copyright  notice  and  this permission  notice  shall  be
included in all copies or substantial portions of the Software.

THE  SOFTWARE IS  PROVIDED  "AS  IS", WITHOUT  WARRANTY  OF ANY  KIND,
EXPRESS OR  IMPLIED, INCLUDING  BUT NOT LIMITED  TO THE  WARRANTIES OF
MERCHANTABILITY,    FITNESS    FOR    A   PARTICULAR    PURPOSE    AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
OF CONTRACT, TORT OR OTHERWISE,  ARISING FROM, OUT OF OR IN CONNECTION
WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
````

### E035: LICENSE

Original locations:

- `BOOT-INF/lib/classmate-1.7.3.jar!/META-INF/LICENSE`

````text
This copy of Java ClassMate library is licensed under Apache (Software) License,
version 2.0 ("the License").
See the License for details about distribution rights, and the specific rights regarding derivate works.

You may obtain a copy of the License at:

http://www.apache.org/licenses/LICENSE-2.0
````

### E036: NOTICE

Original locations:

- `BOOT-INF/lib/classmate-1.7.3.jar!/META-INF/NOTICE`

````text
Java ClassMate library was originally written by Tatu Saloranta (tatu.saloranta@iki.fi)

Other developers who have contributed code are:

* Brian Langel

## Copyright

Copyright 2007-, Tatu Saloranta (tatu.saloranta@iki.fi)
````

### E037: NOTICE

Original locations:

- `BOOT-INF/lib/log4j-api-2.25.5.jar!/META-INF/NOTICE`

````text
Apache Log4j API
Copyright 1999-2026 The Apache Software Foundation


This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).
````

### E038: LICENSE.libdivsufsort.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.libdivsufsort.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.libdivsufsort.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.libdivsufsort.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.libdivsufsort.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.libdivsufsort.txt`

````text
Copyright (c) 2003-2008 Yuta Mori All Rights Reserved.

Permission is hereby granted, free of charge, to any person
obtaining a copy of this software and associated documentation
files (the "Software"), to deal in the Software without
restriction, including without limitation the rights to use,
copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following
conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR
OTHER DEALINGS IN THE SOFTWARE.
````

### E039: LICENSE.jboss-marshalling.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.jboss-marshalling.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.commons-logging.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.commons-lang.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.log4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.jctools.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.commons-logging.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.jctools.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.commons-lang.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.log4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.jboss-marshalling.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.commons-logging.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.commons-lang.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.jboss-marshalling.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.log4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.jctools.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.commons-logging.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.commons-lang.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.jboss-marshalling.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.jctools.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.log4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.jboss-marshalling.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.log4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.commons-lang.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.commons-logging.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.jctools.txt`

````text
Apache License
                           Version 2.0, January 2004
                        https://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS
````

### E040: LICENSE.hyper-hpack.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.hyper-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.hyper-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.hyper-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.hyper-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.hyper-hpack.txt`

````text
The MIT License (MIT)

Copyright (c) 2014 Cory Benfield

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
````

### E041: LICENSE.boringssl.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.boringssl.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.boringssl.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.boringssl.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.boringssl.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.boringssl.txt`

````text
Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright [yyyy] [name of copyright owner]

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.


Licenses for support code
-------------------------

Parts of the TLS test suite are under the Go license. This code is not included
in BoringSSL (i.e. libcrypto and libssl) when compiled, however, so
distributing code linked against BoringSSL does not trigger this license:

Copyright (c) 2009 The Go Authors. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

   * Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.
   * Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.
   * Neither the name of Google Inc. nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E042: LICENSE.jbzip2.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.jbzip2.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.jbzip2.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.jbzip2.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.jbzip2.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.jbzip2.txt`

````text
Copyright (c) 2010-2011 Matthew J. Francis and Contributors of the jbzip2 Project

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
````

### E043: LICENSE.nghttp2-hpack.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.nghttp2-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.nghttp2-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.nghttp2-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.nghttp2-hpack.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.nghttp2-hpack.txt`

````text
The MIT License

Copyright (c) 2012, 2014, 2015, 2016 Tatsuhiro Tsujikawa
Copyright (c) 2012, 2014, 2015, 2016 nghttp2 contributors

Permission is hereby granted, free of charge, to any person obtaining
a copy of this software and associated documentation files (the
"Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to
permit persons to whom the Software is furnished to do so, subject to
the following conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
````

### E044: LICENSE.jsr166y.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.jsr166y.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.jsr166y.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.jsr166y.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.jsr166y.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.jsr166y.txt`

````text
The person or persons who have associated work with this document (the
"Dedicator" or "Certifier") hereby either (a) certifies that, to the best of
his knowledge, the work of authorship identified is in the public domain of
the country from which the work is published, or (b) hereby dedicates whatever
copyright the dedicators holds in the work of authorship identified below (the
"Work") to the public domain. A certifier, moreover, dedicates any copyright
interest he may have in the associated work, and for these purposes, is
described as a "dedicator" below.

A certifier has taken reasonable steps to verify the copyright status of this
work. Certifier recognizes that his good faith efforts may not shield him from
liability if in fact the work certified is not in the public domain.

Dedicator makes this dedication for the benefit of the public at large and to
the detriment of the Dedicator's heirs and successors. Dedicator intends this
dedication to be an overt act of relinquishment in perpetuity of all present
and future rights under copyright law, whether vested or contingent, in the
Work. Dedicator understands that such relinquishment of all rights includes
the relinquishment of all rights to enforce (by lawsuit or otherwise) those
copyrights in the Work.

Dedicator recognizes that, once placed in the public domain, the Work may be
freely reproduced, distributed, transmitted, used, modified, built upon, or
otherwise exploited by anyone for any purpose, commercial or non-commercial,
and in any way, including by methods that have not yet been invented or
conceived.
````

### E045: LICENSE.base64.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.base64.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.base64.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.base64.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.base64.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.base64.txt`

````text
The person or persons who have associated work with this document (the
"Dedicator" or "Certifier") hereby either (a) certifies that, to the best of
his knowledge, the work of authorship identified is in the public domain of
the country from which the work is published, or (b) hereby dedicates whatever
copyright the dedicators holds in the work of authorship identified below (the
"Work") to the public domain. A certifier, moreover, dedicates any copyright
interest he may have in the associated work, and for these purposes, is
described as a "dedicator" below.

A certifier has taken reasonable steps to verify the copyright status of this
work. Certifier recognizes that his good faith efforts may not shield him from
liability if in fact the work certified is not in the public domain.

Dedicator makes this dedication for the benefit of the public at large and to
the detriment of the Dedicator's heirs and successors. Dedicator intends this
dedication to be an overt act of relinquishment in perpetuate of all present
and future rights under copyright law, whether vested or contingent, in the
Work. Dedicator understands that such relinquishment of all rights includes
the relinquishment of all rights to enforce (by lawsuit or otherwise) those
copyrights in the Work.

Dedicator recognizes that, once placed in the public domain, the Work may be
freely reproduced, distributed, transmitted, used, modified, built upon, or
otherwise exploited by anyone for any purpose, commercial or non-commercial,
and in any way, including by methods that have not yet been invented or
conceived.
````

### E046: LICENSE.protobuf.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.protobuf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.protobuf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.protobuf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.protobuf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.protobuf.txt`

````text
Protocol Buffers - Google's data interchange format
Copyright 2013 Google Inc.  All rights reserved.
https://developers.google.com/protocol-buffers/

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

    * Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.
    * Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.
    * Neither the name of Google Inc. nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

Code generated by the Protocol Buffer compiler is owned by the owner
of the input file used when generating it.  This code is not
standalone and requires a support library to be linked with it.  This
support library is itself covered by the above license.
````

### E047: LICENSE.compress-lzf.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.compress-lzf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.compress-lzf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.compress-lzf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.compress-lzf.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.compress-lzf.txt`

````text
Copyright 2009-2010 Ning, Inc.

Licensed under the Apache License, Version 2.0 (the "License"); you may not
use this file except in compliance with the License. You may obtain a copy of
the License at https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,WITHOUT
WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
License for the specific language governing permissions and limitations under
the License.
````

### E048: LICENSE.slf4j.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.slf4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.slf4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.slf4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.slf4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.slf4j.txt`

````text
/*
 * Copyright (c) 2004-2007 QOS.ch
 * All rights reserved.
 *
 * Permission is hereby granted, free  of charge, to any person obtaining
 * a  copy  of this  software  and  associated  documentation files  (the
 * "Software"), to  deal in  the Software without  restriction, including
 * without limitation  the rights to  use, copy, modify,  merge, publish,
 * distribute,  sublicense, and/or sell  copies of  the Software,  and to
 * permit persons to whom the Software  is furnished to do so, subject to
 * the following conditions:
 *
 * The  above  copyright  notice  and  this permission  notice  shall  be
 * included in all copies or substantial portions of the Software.
 *
 * THE  SOFTWARE IS  PROVIDED  "AS  IS", WITHOUT  WARRANTY  OF ANY  KIND,
 * EXPRESS OR  IMPLIED, INCLUDING  BUT NOT LIMITED  TO THE  WARRANTIES OF
 * MERCHANTABILITY,    FITNESS    FOR    A   PARTICULAR    PURPOSE    AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
 * LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
 * OF CONTRACT, TORT OR OTHERWISE,  ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
````

### E049: LICENSE.jfastlz.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.jfastlz.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.jfastlz.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.jfastlz.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.jfastlz.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.jfastlz.txt`

````text
The MIT License

Copyright (c) 2009 William Kinney

Permission is hereby granted, free of charge, to any person
obtaining a copy of this software and associated documentation
files (the "Software"), to deal in the Software without
restriction, including without limitation the rights to use,
copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following
conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR
OTHER DEALINGS IN THE SOFTWARE.
````

### E050: LICENSE.lzma-java.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.lzma-java.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.caliper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.mvn-wrapper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.brotli4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.lz4.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.brotli4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.lz4.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.lzma-java.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.caliper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.mvn-wrapper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.mvn-wrapper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.lz4.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.lzma-java.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.brotli4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.caliper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.lz4.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.lzma-java.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.brotli4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.mvn-wrapper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.caliper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/LICENSE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.brotli4j.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.caliper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.mvn-wrapper.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.lz4.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.lzma-java.txt`

````text
Apache License
                           Version 2.0, January 2004
                        https://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright [yyyy] [name of copyright owner]

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       https://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
````

### E051: LICENSE.quiche.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.quiche.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.quiche.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.quiche.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.quiche.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.quiche.txt`

````text
Copyright (C) 2018-2019, Cloudflare, Inc.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

    * Redistributions of source code must retain the above copyright
      notice, this list of conditions and the following disclaimer.

    * Redistributions in binary form must reproduce the above copyright
      notice, this list of conditions and the following disclaimer in the
      documentation and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL <COPYRIGHT HOLDER> BE LIABLE FOR ANY
DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E052: LICENSE.zstd-jni.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.zstd-jni.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.zstd-jni.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.zstd-jni.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.zstd-jni.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.zstd-jni.txt`

````text
Zstd-jni: JNI bindings to Zstd Library

Copyright (c) 2015-present, Luben Karavelov/ All rights reserved.

BSD License

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice, this
  list of conditions and the following disclaimer in the documentation and/or
  other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E053: NOTICE.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/NOTICE.txt`

````text
The Netty Project
                            =================

Please visit the Netty web site for more information:

  * https://netty.io/

Copyright 2014 The Netty Project

The Netty Project licenses this file to you under the Apache License,
version 2.0 (the "License"); you may not use this file except in compliance
with the License. You may obtain a copy of the License at:

  https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
License for the specific language governing permissions and limitations
under the License.

Also, please refer to each LICENSE.<component>.txt file, which is located in
the 'license' directory of the distribution file, for the license terms of the
components that this product depends on.

-------------------------------------------------------------------------------
This product contains the extensions to Java Collections Framework which has
been derived from the works by JSR-166 EG, Doug Lea, and Jason T. Greene:

  * LICENSE:
    * license/LICENSE.jsr166y.txt (Public Domain)
  * HOMEPAGE:
    * http://gee.cs.oswego.edu/cgi-bin/viewcvs.cgi/jsr166/
    * http://viewvc.jboss.org/cgi-bin/viewvc.cgi/jbosscache/experimental/jsr166/

This product contains a modified version of Robert Harder's Public Domain
Base64 Encoder and Decoder, which can be obtained at:

  * LICENSE:
    * license/LICENSE.base64.txt (Public Domain)
  * HOMEPAGE:
    * http://iharder.sourceforge.net/current/java/base64/

This product contains a modified portion of 'Webbit', an event based
WebSocket and HTTP server, which can be obtained at:

  * LICENSE:
    * license/LICENSE.webbit.txt (BSD License)
  * HOMEPAGE:
    * https://github.com/joewalnes/webbit

This product contains a modified portion of 'SLF4J', a simple logging
facade for Java, which can be obtained at:

  * LICENSE:
    * license/LICENSE.slf4j.txt (MIT License)
  * HOMEPAGE:
    * https://www.slf4j.org/

This product contains a modified portion of 'Apache Harmony', an open source
Java SE, which can be obtained at:

  * NOTICE:
    * license/NOTICE.harmony.txt
  * LICENSE:
    * license/LICENSE.harmony.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://archive.apache.org/dist/harmony/

This product contains a modified portion of 'jbzip2', a Java bzip2 compression
and decompression library written by Matthew J. Francis. It can be obtained at:

  * LICENSE:
    * license/LICENSE.jbzip2.txt (MIT License)
  * HOMEPAGE:
    * https://code.google.com/p/jbzip2/

This product contains a modified portion of 'libdivsufsort', a C API library to construct
the suffix array and the Burrows-Wheeler transformed string for any input string of
a constant-size alphabet written by Yuta Mori. It can be obtained at:

  * LICENSE:
    * license/LICENSE.libdivsufsort.txt (MIT License)
  * HOMEPAGE:
    * https://github.com/y-256/libdivsufsort

This product contains a modified portion of Nitsan Wakart's 'JCTools', Java Concurrency Tools for the JVM,
 which can be obtained at:

  * LICENSE:
    * license/LICENSE.jctools.txt (ASL2 License)
  * HOMEPAGE:
    * https://github.com/JCTools/JCTools

This product optionally depends on 'JZlib', a re-implementation of zlib in
pure Java, which can be obtained at:

  * LICENSE:
    * license/LICENSE.jzlib.txt (BSD style License)
  * HOMEPAGE:
    * http://www.jcraft.com/jzlib/

This product optionally depends on 'Compress-LZF', a Java library for encoding and
decoding data in LZF format, written by Tatu Saloranta. It can be obtained at:

  * LICENSE:
    * license/LICENSE.compress-lzf.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/ning/compress

This product optionally depends on 'lz4', a LZ4 Java compression
and decompression library written by Adrien Grand. It can be obtained at:

  * LICENSE:
    * license/LICENSE.lz4.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/jpountz/lz4-java

This product optionally depends on 'lzma-java', a LZMA Java compression
and decompression library, which can be obtained at:

  * LICENSE:
    * license/LICENSE.lzma-java.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/jponge/lzma-java

This product optionally depends on 'zstd-jni', a zstd-jni Java compression
and decompression library, which can be obtained at:

  * LICENSE:
    * license/LICENSE.zstd-jni.txt (BSD)
  * HOMEPAGE:
    * https://github.com/luben/zstd-jni

This product contains a modified portion of 'jfastlz', a Java port of FastLZ compression
and decompression library written by William Kinney. It can be obtained at:

  * LICENSE:
    * license/LICENSE.jfastlz.txt (MIT License)
  * HOMEPAGE:
    * https://code.google.com/p/jfastlz/

This product contains a modified portion of and optionally depends on 'Protocol Buffers', Google's data
interchange format, which can be obtained at:

  * LICENSE:
    * license/LICENSE.protobuf.txt (New BSD License)
  * HOMEPAGE:
    * https://github.com/google/protobuf

This product optionally depends on 'Bouncy Castle Crypto APIs' to generate
a temporary self-signed X.509 certificate when the JVM does not provide the
equivalent functionality.  It can be obtained at:

  * LICENSE:
    * license/LICENSE.bouncycastle.txt (MIT License)
  * HOMEPAGE:
    * https://www.bouncycastle.org/

This product optionally depends on 'Snappy', a compression library produced
by Google Inc, which can be obtained at:

  * LICENSE:
    * license/LICENSE.snappy.txt (New BSD License)
  * HOMEPAGE:
    * https://github.com/google/snappy

This product optionally depends on 'JBoss Marshalling', an alternative Java
serialization API, which can be obtained at:

  * LICENSE:
    * license/LICENSE.jboss-marshalling.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/jboss-remoting/jboss-marshalling

This product optionally depends on 'Caliper', Google's micro-
benchmarking framework, which can be obtained at:

  * LICENSE:
    * license/LICENSE.caliper.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/google/caliper

This product optionally depends on 'Apache Commons Logging', a logging
framework, which can be obtained at:

  * LICENSE:
    * license/LICENSE.commons-logging.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://commons.apache.org/logging/

This product optionally depends on 'Apache Log4J', a logging framework, which
can be obtained at:

  * LICENSE:
    * license/LICENSE.log4j.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://logging.apache.org/log4j/

This product optionally depends on 'Aalto XML', an ultra-high performance
non-blocking XML processor, which can be obtained at:

  * LICENSE:
    * license/LICENSE.aalto-xml.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://wiki.fasterxml.com/AaltoHome

This product contains a modified version of 'HPACK', a Java implementation of
the HTTP/2 HPACK algorithm written by Twitter. It can be obtained at:

  * LICENSE:
    * license/LICENSE.hpack.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/twitter/hpack

This product contains a modified version of 'HPACK', a Java implementation of
the HTTP/2 HPACK algorithm written by Cory Benfield. It can be obtained at:

  * LICENSE:
    * license/LICENSE.hyper-hpack.txt (MIT License)
  * HOMEPAGE:
    * https://github.com/python-hyper/hpack/

This product contains a modified version of 'HPACK', a Java implementation of
the HTTP/2 HPACK algorithm written by Tatsuhiro Tsujikawa. It can be obtained at:

  * LICENSE:
    * license/LICENSE.nghttp2-hpack.txt (MIT License)
  * HOMEPAGE:
    * https://github.com/nghttp2/nghttp2/

This product contains a modified portion of 'Apache Commons Lang', a Java library
provides utilities for the java.lang API, which can be obtained at:

  * LICENSE:
    * license/LICENSE.commons-lang.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://commons.apache.org/proper/commons-lang/


This product contains the Maven wrapper scripts from 'Maven Wrapper', that provides an easy way to ensure a user has everything necessary to run the Maven build.

  * LICENSE:
    * license/LICENSE.mvn-wrapper.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/takari/maven-wrapper

This product contains the dnsinfo.h header file, that provides a way to retrieve the system DNS configuration on MacOS.
This private header is also used by Apple's open source
 mDNSResponder (https://opensource.apple.com/tarballs/mDNSResponder/).

 * LICENSE:
    * license/LICENSE.dnsinfo.txt (Apple Public Source License 2.0)
  * HOMEPAGE:
    * https://www.opensource.apple.com/source/configd/configd-453.19/dnsinfo/dnsinfo.h

This product optionally depends on 'Brotli4j', Brotli compression and
decompression for Java., which can be obtained at:

  * LICENSE:
    * license/LICENSE.brotli4j.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://github.com/hyperxpro/Brotli4j

This product is statically linked against Quiche.

 * LICENSE:
    * license/LICENSE.quiche.txt (BSD2)
  * HOMEPAGE:
    * https://github.com/cloudflare/quiche


This product is statically linked against boringssl.

  * LICENSE
    * license/LICENSE.boringssl.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://boringssl.googlesource.com/boringssl/
````

### E054: LICENSE.aalto-xml.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.aalto-xml.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.aalto-xml.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.aalto-xml.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.aalto-xml.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.aalto-xml.txt`

````text
This copy of Aalto XML processor is licensed under the
Apache (Software) License, version 2.0 ("the License").
See the License for details about distribution rights, and the
specific rights regarding derivate works.

You may obtain a copy of the License at:

https://www.apache.org/licenses/

A copy is also included with both the downloadable source code package
and jar that contains class bytecodes, as file "ASL 2.0". In both cases,
that file should be located next to this file: in source distribution
the location should be "release-notes/asl"; and in jar "META-INF/"
````

### E055: LICENSE.webbit.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.webbit.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.webbit.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.webbit.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.webbit.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.webbit.txt`

````text
(BSD License: https://www.opensource.org/licenses/bsd-license)

Copyright (c) 2011, Joe Walnes, Aslak Hellesøy and contributors
All rights reserved.

Redistribution and use in source and binary forms, with or
without modification, are permitted provided that the
following conditions are met:

* Redistributions of source code must retain the above
  copyright notice, this list of conditions and the
  following disclaimer.

* Redistributions in binary form must reproduce the above
  copyright notice, this list of conditions and the
  following disclaimer in the documentation and/or other
  materials provided with the distribution.

* Neither the name of the Webbit nor the names of
  its contributors may be used to endorse or promote products
  derived from this software without specific prior written
  permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND
CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES,
INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE
GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR
BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT
OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.
````

### E056: LICENSE.bouncycastle.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.bouncycastle.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.bouncycastle.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.bouncycastle.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.bouncycastle.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.bouncycastle.txt`

````text
The MIT License (MIT)

Copyright (c) 2000 - 2013 The Legion of the Bouncy Castle Inc.
                          (https://www.bouncycastle.org)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
````

### E057: LICENSE.snappy.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.snappy.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.snappy.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.snappy.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.snappy.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.snappy.txt`

````text
Copyright 2011, Google Inc.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

* Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.
* Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.
* Neither the name of Google Inc. nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E058: LICENSE.jzlib.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.jzlib.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.jzlib.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.jzlib.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.jzlib.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.jzlib.txt`

````text
Copyright (c) 2000,2001,2002,2003,2004 ymnk, JCraft,Inc. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

  1. Redistributions of source code must retain the above copyright notice,
     this list of conditions and the following disclaimer.

  2. Redistributions in binary form must reproduce the above copyright
     notice, this list of conditions and the following disclaimer in
     the documentation and/or other materials provided with the distribution.

  3. The names of the authors may not be used to endorse or promote products
     derived from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED ``AS IS'' AND ANY EXPRESSED OR IMPLIED WARRANTIES,
INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL JCRAFT,
INC. OR ANY CONTRIBUTORS TO THIS SOFTWARE BE LIABLE FOR ANY DIRECT, INDIRECT,
INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA,
OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE,
EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### E059: LICENSE.dnsinfo.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/LICENSE.dnsinfo.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/LICENSE.dnsinfo.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/LICENSE.dnsinfo.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/LICENSE.dnsinfo.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/LICENSE.dnsinfo.txt`

````text
/*
 * Copyright (c) 2004-2006, 2008, 2009, 2011 Apple Inc. All rights reserved.
 *
 * @APPLE_LICENSE_HEADER_START@
 *
 * This file contains Original Code and/or Modifications of Original Code
 * as defined in and that are subject to the Apple Public Source License
 * Version 2.0 (the 'License'). You may not use this file except in
 * compliance with the License. Please obtain a copy of the License at
 * https://www.opensource.apple.com/apsl/ and read it before using this
 * file.
 *
 * The Original Code and all software distributed under the License are
 * distributed on an 'AS IS' basis, WITHOUT WARRANTY OF ANY KIND, EITHER
 * EXPRESS OR IMPLIED, AND APPLE HEREBY DISCLAIMS ALL SUCH WARRANTIES,
 * INCLUDING WITHOUT LIMITATION, ANY WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE, QUIET ENJOYMENT OR NON-INFRINGEMENT.
 * Please see the License for the specific language governing rights and
 * limitations under the License.
 *
 * @APPLE_LICENSE_HEADER_END@
 */
````

### E060: NOTICE.harmony.txt

Original locations:

- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-x86_64.jar!/META-INF/license/NOTICE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-linux-aarch_64.jar!/META-INF/license/NOTICE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-x86_64.jar!/META-INF/license/NOTICE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-osx-aarch_64.jar!/META-INF/license/NOTICE.harmony.txt`
- `BOOT-INF/lib/netty-codec-native-quic-4.2.18.Final-windows-x86_64.jar!/META-INF/license/NOTICE.harmony.txt`

````text
Apache Harmony

Copyright 2006, 2010 The Apache Software Foundation.

This product includes software developed at
The Apache Software Foundation (https://www.apache.org/).
````

### E061: LICENSE.txt

Original locations:

- `BOOT-INF/lib/checker-qual-3.55.1.jar!/META-INF/LICENSE.txt`

````text
Checker Framework qualifiers
Copyright 2004-present by the Checker Framework developers

MIT License:

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
````

### SQLite JDBC

The Apache-2.0 text is reproduced above. The driver also includes the following
notice in `META-INF/maven/org.xerial/sqlite-jdbc/LICENSE.zentus`.

```text
Copyright (c) 2006, David Crawshaw.  All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright
   notice, this list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright
   notice, this list of conditions and the following disclaimer in the
   documentation and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE REGENTS AND CONTRIBUTORS ``AS IS'' AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED.  IN NO EVENT SHALL THE REGENTS OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS
OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION)
HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY
OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF
SUCH DAMAGE.
```

### E062: NOTICE.txt

Original locations:

- `BOOT-INF/lib/spring-boot-data-commons-4.1.3.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-data-jdbc-4.1.3.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-flyway-4.1.3.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-jdbc-4.1.3.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-persistence-4.1.3.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-sql-4.1.3.jar!/META-INF/NOTICE.txt`
- `BOOT-INF/lib/spring-boot-transaction-4.1.3.jar!/META-INF/NOTICE.txt`

````text
Spring Boot 4.1.3
Copyright (c) 2012-2026 VMware, Inc.

This product is licensed to you under the Apache License, Version 2.0
(the "License"). You may not use this product except in compliance with
the License.
````

### E063: notice.txt

Original locations:

- `BOOT-INF/lib/spring-data-commons-4.1.3.jar!/META-INF/notice.txt`

````text
Spring Data Commons 4.1.3 (2026.0.3)
Copyright (c) [2010-2026] Pivotal Software, Inc.

This product is licensed to you under the Apache License, Version 2.0 (the "License").
You may not use this product except in compliance with the License.

This product may include a number of subcomponents with
separate copyright notices and license terms. Your use of the source
code for the these subcomponents is subject to the terms and
conditions of the subcomponent's license, as noted in the LICENSE file.
````

### E064: notice.txt

Original locations:

- `BOOT-INF/lib/spring-data-jdbc-4.1.3.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-data-relational-4.1.3.jar!/META-INF/notice.txt`

````text
Spring Data Relational 4.1.3 (2026.0.3)
Copyright (c) [2017-2026] Pivotal Software, Inc.

This product is licensed to you under the Apache License, Version 2.0 (the "License").
You may not use this product except in compliance with the License.

This product may include a number of subcomponents with
separate copyright notices and license terms. Your use of the source
code for the these subcomponents is subject to the terms and
conditions of the subcomponent's license, as noted in the LICENSE file.
````

### E065: license.txt

Original locations:

- `BOOT-INF/lib/spring-jdbc-7.0.11.jar!/META-INF/license.txt`
- `BOOT-INF/lib/spring-tx-7.0.11.jar!/META-INF/license.txt`

````text
Apache License
                           Version 2.0, January 2004
                        https://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS

   APPENDIX: How to apply the Apache License to your work.

      To apply the Apache License to your work, attach the following
      boilerplate notice, with the fields enclosed by brackets "[]"
      replaced with your own identifying information. (Don't include
      the brackets!)  The text should be enclosed in the appropriate
      comment syntax for the file format. We also recommend that a
      file or class name and description of purpose be included on the
      same "printed page" as the copyright notice for easier
      identification within third-party archives.

   Copyright [yyyy] [name of copyright owner]

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       https://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.


=======================================================================

SPRING FRAMEWORK ${version} SUBCOMPONENTS:

Spring Framework ${version} includes a number of subcomponents
with separate copyright notices and license terms. The product that
includes this file does not necessarily use all the open source
subcomponents referred to below. Your use of the source
code for these subcomponents is subject to the terms and
conditions of the following licenses.


>>> ASM 9.9.1 (org.ow2.asm:asm:9.9.1):

Copyright (c) 2000-2011 INRIA, France Telecom
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright
   notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
   notice, this list of conditions and the following disclaimer in the
   documentation and/or other materials provided with the distribution.

3. Neither the name of the copyright holders nor the names of its
   contributors may be used to endorse or promote products derived from
   this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF
THE POSSIBILITY OF SUCH DAMAGE.

Copyright (c) 1999-2009, OW2 Consortium <https://www.ow2.org/>


>>> CGLIB 3.3 (cglib:cglib:3.3):

Per the LICENSE file in the CGLIB distribution, CGLIB 3.3 is licensed
under the Apache License, version 2.0, the text of which is included above.


>>> JavaPoet 0.10.0 (com.palantir.javapoet:javapoet:0.10.0):

Per the LICENSE file in the JavaPoet distribution, JavaPoet 0.10.0 is licensed
under the Apache License, version 2.0, the text of which is included above.


>>> Objenesis 3.5 (org.objenesis:objenesis:3.5):

Per the LICENSE file in the Objenesis distribution downloaded from
http://objenesis.org/download.html, Objenesis 3.5 is licensed under the
Apache License, version 2.0, the text of which is included above.

Per the NOTICE file in the Objenesis distribution downloaded from
http://objenesis.org/download.html and corresponding to section 4d of the
Apache License, Version 2.0, in this case for Objenesis:

Objenesis
Copyright 2006-2026 Joe Walnes, Henri Tremblay, Leonardo Mesquita


===============================================================================

To the extent any open source components are licensed under the EPL and/or
other similar licenses that require the source code and/or modifications to
source code to be made available (as would be noted above), you may obtain a
copy of the source code corresponding to the binaries for such open source
components and modifications thereto, if any, (the "Source Files"), by
downloading the Source Files from https://spring.io/projects, Pivotal's website
at https://network.pivotal.io/open-source, or by sending a request, with your
name and address to: Pivotal Software, Inc., 875 Howard Street, 5th floor, San
Francisco, CA 94103, Attention: General Counsel. All such requests should
clearly specify: OPEN SOURCE FILES REQUEST, Attention General Counsel. Pivotal
can mail a copy of the Source Files to you on a CD or equivalent physical
medium.

This offer to obtain a copy of the Source Files is valid for three years from
the date you acquired this Software product. Alternatively, the Source Files
may accompany the Software.
````

### E066: notice.txt

Original locations:

- `BOOT-INF/lib/spring-jdbc-7.0.11.jar!/META-INF/notice.txt`
- `BOOT-INF/lib/spring-tx-7.0.11.jar!/META-INF/notice.txt`

````text
Spring Framework 7.0.11
Copyright (c) 2002-2026 Broadcom Inc.

This product is licensed to you under the Apache License, Version 2.0
(the "License"). You may not use this product except in compliance with
the License.

This product may include a number of subcomponents with separate
copyright notices and license terms. Your use of the source code for
these subcomponents is subject to the terms and conditions of the
subcomponent's license, as noted in the license.txt file.
````

## Supplemental upstream licenses and notices

The standard Apache License, Version 2.0 is included in full in
[E001](#e001-license). Where an upstream
release provides that same standard license without project-specific additions,
the source link and component mapping are recorded below and that full text
applies. Project-specific notices and other license texts are reproduced in full.

### U001: Spring AI 2.0.1

Applies to:

- `spring-ai-starter-mcp-server-webflux-2.0.1.jar`
- `spring-ai-mcp-2.0.1.jar`
- `spring-ai-mcp-annotations-2.0.1.jar`
- `spring-ai-model-2.0.1.jar`
- `spring-ai-template-st-2.0.1.jar`
- `spring-ai-commons-2.0.1.jar`
- `mcp-spring-webflux-2.0.1.jar`
- `spring-ai-autoconfigure-mcp-server-webflux-2.0.1.jar`
- `spring-ai-autoconfigure-mcp-server-common-2.0.1.jar`

Upstream text: [spring-ai](https://raw.githubusercontent.com/spring-projects/spring-ai/v2.0.1/LICENSE.txt).

License: Apache-2.0; complete standard text in E001.

### U002: Flyway PostgreSQL module 12.4.0

Applies to:

- `flyway-database-postgresql-12.4.0.jar`

The module shares the Apache-2.0 license with `flyway-core` 12.4.0. The embedded Red Gate copyright/license statement is retained in the Flyway Core embedded section above. Upstream release: https://github.com/flyway/flyway/tree/flyway-12.4.0.

### U003: ZAP Java Client API 1.17.0

Applies to:

- `zap-clientapi-1.17.0.jar`

Upstream text: [zap-api-license](https://raw.githubusercontent.com/zaproxy/zap-api-java/v1.17.0/LICENSE).

License: Apache-2.0; complete standard text in E001.

### U004: Victools JSON Schema Generator 5.0.0

Applies to:

- `jsonschema-generator-5.0.0.jar`
- `jsonschema-module-jackson-5.0.0.jar`
- `jsonschema-module-swagger-2-5.0.0.jar`

Upstream text: [victools](https://raw.githubusercontent.com/victools/jsonschema-generator/v5.0.0/LICENSE).

License: Apache-2.0; complete standard text in E001.

### U005: Java MCP SDK 2.0.0

Applies to:

- `mcp-2.0.0.jar`
- `mcp-json-jackson3-2.0.0.jar`
- `mcp-core-2.0.0.jar`

Upstream text: [mcp-sdk](https://raw.githubusercontent.com/modelcontextprotocol/java-sdk/v2.0.0/LICENSE).


````text
MIT License

Copyright (c) 2025 the original author or authors.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
````

### U006: NetworkNT JSON Schema Validator 3.0.0

Applies to:

- `json-schema-validator-3.0.0.jar`

Upstream text: [networknt-license](https://raw.githubusercontent.com/networknt/json-schema-validator/3.0.0/LICENSE).

License: Apache-2.0; complete standard text in E001.


Upstream text: [networknt-notice](https://raw.githubusercontent.com/networknt/json-schema-validator/3.0.0/NOTICE).


````text
JSON Schema Validator
Copyright (c) 2016 and onwards Network New Technologies Inc.

// ------------------------------------------------------------------
// NOTICE file corresponding to the section 4d of The Apache License,
// Version 2.0, in this case for
// ------------------------------------------------------------------

Apache Commons Validator
Copyright 2001-2023 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).
````

### U007: JSpecify 1.0.1

Applies to:

- `jspecify-1.0.1.jar`

Upstream text: [jspecify](https://raw.githubusercontent.com/jspecify/jspecify/v1.0.1/LICENSE).

License: Apache-2.0; complete standard text in E001.

### U008: Prometheus Java Metrics 1.7.0

Applies to:

- `prometheus-metrics-core-1.7.0.jar`
- `prometheus-metrics-tracer-common-1.7.0.jar`
- `prometheus-metrics-exposition-formats-1.7.0.jar`
- `prometheus-metrics-exposition-textformats-1.7.0.jar`
- `prometheus-metrics-model-1.7.0.jar`
- `prometheus-metrics-config-1.7.0.jar`

Upstream text: [prometheus-license](https://raw.githubusercontent.com/prometheus/client_java/v1.7.0/LICENSE).

License: Apache-2.0; complete standard text in E001.


Upstream text: [prometheus-notice](https://raw.githubusercontent.com/prometheus/client_java/v1.7.0/NOTICE).


````text
Prometheus instrumentation library for JVM applications
Copyright 2012-2015 The Prometheus Authors

This product includes software developed at
Boxever Ltd. (http://www.boxever.com/).

This product includes software developed at
SoundCloud Ltd. (http://soundcloud.com/).

This product includes software developed as part of the
Ocelli project by Netflix Inc. (https://github.com/Netflix/ocelli/).
````

### U009: SnakeYAML 2.6

Applies to:

- `snakeyaml-2.6.jar`

Upstream text: [snakeyaml-license](https://bitbucket.org/snakeyaml/snakeyaml/raw/snakeyaml-2.6/LICENSE.txt).

License: Apache-2.0; complete standard text in E001.

### U010: SnakeYAML Engine 3.0.1

Applies to:

- `snakeyaml-engine-3.0.1.jar`

Upstream text: [snakeyaml-engine-license](https://bitbucket.org/snakeyaml/snakeyaml-engine/raw/snakeyaml-engine-3.0.1/LICENSE.txt).

License: Apache-2.0; complete standard text in E001.

### U011: Reactive Streams 1.0.4

Applies to:

- `reactive-streams-1.0.4.jar`

Upstream text: [reactive-streams](https://raw.githubusercontent.com/reactive-streams/reactive-streams-jvm/v1.0.4/LICENSE).


````text
MIT No Attribution

Copyright 2014 Reactive Streams

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
````

### U012: ANTLR 4 Java Runtime 4.13.1

Applies to:

- `antlr4-runtime-4.13.1.jar`

Additional copyright in the published runtime sources: `Copyright (c) 2012-2017 The ANTLR Project. All rights reserved.`


Upstream text: [antlr4](https://raw.githubusercontent.com/antlr/antlr4/4.13.1/LICENSE.txt).


````text
Copyright (c) 2012-2022 The ANTLR Project. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

3. Neither name of copyright holders nor the names of its contributors
may be used to endorse or promote products derived from this software
without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
``AS IS'' AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED.  IN NO EVENT SHALL THE REGENTS OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO,
PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR
PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### U013: ANTLR 3 Java Runtime 3.5.3

Applies to:

- `antlr-runtime-3.5.3.jar`

The following BSD license headers are reproduced from the [published Java runtime source artifact](https://repo.maven.apache.org/maven2/org/antlr/antlr-runtime/3.5.3/antlr-runtime-3.5.3-sources.jar).


Source files: `org/antlr/runtime/DFA.java`, `org/antlr/runtime/ANTLRStringStream.java`, `org/antlr/runtime/misc/Stats.java`, `org/antlr/runtime/misc/IntArray.java`, `org/antlr/runtime/misc/LookaheadStream.java`, `org/antlr/runtime/misc/FastQueue.java`, `org/antlr/runtime/tree/TreeRuleReturnScope.java`, `org/antlr/runtime/tree/TreeFilter.java`, `org/antlr/runtime/tree/TreeNodeStream.java`, `org/antlr/runtime/tree/TreeRewriter.java`, `org/antlr/runtime/tree/Tree.java`, `org/antlr/runtime/tree/RewriteRuleElementStream.java`, `org/antlr/runtime/tree/CommonTreeNodeStream.java`, `org/antlr/runtime/tree/TreeVisitorAction.java`, `org/antlr/runtime/tree/RewriteEarlyExitException.java`, `org/antlr/runtime/tree/CommonTree.java`, `org/antlr/runtime/tree/BufferedTreeNodeStream.java`, `org/antlr/runtime/tree/TreePatternLexer.java`, `org/antlr/runtime/tree/TreeIterator.java`, `org/antlr/runtime/tree/TreeWizard.java`, `org/antlr/runtime/tree/CommonErrorNode.java`, `org/antlr/runtime/tree/TreeAdaptor.java`, `org/antlr/runtime/tree/RewriteEmptyStreamException.java`, `org/antlr/runtime/tree/RewriteRuleSubtreeStream.java`, `org/antlr/runtime/tree/BaseTree.java`, `org/antlr/runtime/tree/ParseTree.java`, `org/antlr/runtime/tree/RewriteCardinalityException.java`, `org/antlr/runtime/tree/BaseTreeAdaptor.java`, `org/antlr/runtime/tree/TreeVisitor.java`, `org/antlr/runtime/tree/DOTTreeGenerator.java`, `org/antlr/runtime/tree/TreeParser.java`, `org/antlr/runtime/tree/CommonTreeAdaptor.java`, `org/antlr/runtime/tree/RewriteRuleTokenStream.java`, `org/antlr/runtime/tree/RewriteRuleNodeStream.java`, `org/antlr/runtime/tree/TreePatternParser.java`, `org/antlr/runtime/TokenSource.java`, `org/antlr/runtime/CommonTokenStream.java`, `org/antlr/runtime/ClassicToken.java`, `org/antlr/runtime/BitSet.java`, `org/antlr/runtime/Parser.java`, `org/antlr/runtime/ANTLRFileStream.java`, `org/antlr/runtime/ANTLRInputStream.java`, `org/antlr/runtime/RecognizerSharedState.java`, `org/antlr/runtime/MismatchedTreeNodeException.java`, `org/antlr/runtime/BufferedTokenStream.java`, `org/antlr/runtime/CharStream.java`, `org/antlr/runtime/TokenStream.java`, `org/antlr/runtime/TokenRewriteStream.java`, `org/antlr/runtime/ANTLRReaderStream.java`, `org/antlr/runtime/MismatchedSetException.java`, `org/antlr/runtime/IntStream.java`, `org/antlr/runtime/MismatchedRangeException.java`, `org/antlr/runtime/MismatchedTokenException.java`, `org/antlr/runtime/MissingTokenException.java`, `org/antlr/runtime/RuleReturnScope.java`, `org/antlr/runtime/ParserRuleReturnScope.java`, `org/antlr/runtime/FailedPredicateException.java`, `org/antlr/runtime/MismatchedNotSetException.java`, `org/antlr/runtime/LegacyCommonTokenStream.java`, `org/antlr/runtime/UnbufferedTokenStream.java`, `org/antlr/runtime/SerializedGrammar.java`, `org/antlr/runtime/Lexer.java`, `org/antlr/runtime/BaseRecognizer.java`, `org/antlr/runtime/EarlyExitException.java`, `org/antlr/runtime/NoViableAltException.java`, `org/antlr/runtime/Token.java`, `org/antlr/runtime/UnwantedTokenException.java`, `org/antlr/runtime/RecognitionException.java`, `org/antlr/runtime/CommonToken.java`, `org/antlr/runtime/debug/Tracer.java`, `org/antlr/runtime/debug/TraceDebugEventListener.java`, `org/antlr/runtime/debug/DebugTokenStream.java`, `org/antlr/runtime/debug/DebugTreeNodeStream.java`, `org/antlr/runtime/debug/DebugEventRepeater.java`, `org/antlr/runtime/debug/RemoteDebugEventSocketListener.java`, `org/antlr/runtime/debug/DebugParser.java`, `org/antlr/runtime/debug/DebugEventSocketProxy.java`, `org/antlr/runtime/debug/DebugTreeParser.java`, `org/antlr/runtime/debug/DebugEventListener.java`, `org/antlr/runtime/debug/Profiler.java`, `org/antlr/runtime/debug/DebugEventHub.java`, `org/antlr/runtime/debug/ParseTreeBuilder.java`, `org/antlr/runtime/debug/DebugTreeAdaptor.java`, `org/antlr/runtime/debug/BlankDebugEventListener.java`, `org/antlr/runtime/CharStreamState.java`.


````text
[The "BSD license"]
 Copyright (c) 2005-2009 Terence Parr
 All rights reserved.

 Redistribution and use in source and binary forms, with or without
 modification, are permitted provided that the following conditions
 are met:
 1. Redistributions of source code must retain the above copyright
     notice, this list of conditions and the following disclaimer.
 2. Redistributions in binary form must reproduce the above copyright
     notice, this list of conditions and the following disclaimer in the
     documentation and/or other materials provided with the distribution.
 3. The name of the author may not be used to endorse or promote products
     derived from this software without specific prior written permission.

 THIS SOFTWARE IS PROVIDED BY THE AUTHOR ``AS IS'' AND ANY EXPRESS OR
 IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY DIRECT, INDIRECT,
 INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
 NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF
 THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````


Source files: `org/antlr/runtime/tree/PositionTrackingStream.java`.


````text
[The "BSD license"]
 Copyright (c) 2012 Terence Parr
 Copyright (c) 2012 Sam Harwell
 All rights reserved.

 Redistribution and use in source and binary forms, with or without
 modification, are permitted provided that the following conditions
 are met:
 1. Redistributions of source code must retain the above copyright
     notice, this list of conditions and the following disclaimer.
 2. Redistributions in binary form must reproduce the above copyright
     notice, this list of conditions and the following disclaimer in the
     documentation and/or other materials provided with the distribution.
 3. The name of the author may not be used to endorse or promote products
     derived from this software without specific prior written permission.

 THIS SOFTWARE IS PROVIDED BY THE AUTHOR ``AS IS'' AND ANY EXPRESS OR
 IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY DIRECT, INDIRECT,
 INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
 NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF
 THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### U014: Logback 1.6.4

Applies to:

- `logback-classic-1.6.4.jar`
- `logback-core-1.6.4.jar`

This distribution uses EPL-2.0. The complete license is reproduced in [E008](#e008-license-epl-20txt).


Additional copyright in the published runtime sources: `Copyright (C) 1999-2026, QOS.ch. All rights reserved.`


Upstream text: [logback](https://raw.githubusercontent.com/qos-ch/logback/v_1.6.4/LICENSE.txt).


````text
Logback LICENSE
---------------

Logback: the reliable, generic, fast and flexible logging framework.
Copyright (C) 1999-2024, QOS.ch. All rights reserved.

This program and the accompanying materials are dual-licensed under
either the terms of the Eclipse Public License v2.0 as published by
the Eclipse Foundation

  or (per the licensee's choosing)

under the terms of the GNU Lesser General Public License version 2.1
as published by the Free Software Foundation.
````

### U015: Nimbus JOSE + JWT 10.9.1

Applies to:

- `nimbus-jose-jwt-10.9.1.jar`

Upstream text: [nimbus-license](https://bitbucket.org/connect2id/nimbus-jose-jwt/raw/10.9.1/LICENSE.txt).

License: Apache-2.0; complete standard text in E001.

### U016: Jakarta Validation API 3.1.1

Applies to:

- `jakarta.validation-api-3.1.1.jar`

Upstream text: [validation-license](https://raw.githubusercontent.com/jakartaee/validation/3.1.1/license.txt).

License: Apache-2.0; complete standard text in E001.


Upstream text: [validation-copyright](https://raw.githubusercontent.com/jakartaee/validation/3.1.1/copyright.txt).


````text
# List of contributors

Red Hat Inc.
Akira Kawauchi
Davide D'Alto
Dhanji R. Prasanna
Emmanuel Bernard
Gavin King
Gerhard Petracek
Guillaume Smet
Gunnar Morling
Hardy Ferentschik
Hendrik Ebbers
Kevin Pollet
Sebastian Thomschke
````


Upstream text: [validation-notice](https://raw.githubusercontent.com/jakartaee/validation/3.1.1/NOTICE.md).


````text
# Notices for Eclipse Jakarta Validation

This content is produced and maintained by the Eclipse Jakarta Validation
project.

* Project home: https://projects.eclipse.org/projects/ee4j.validation

## Trademarks

 Jakarta Validation is a trademark of the Eclipse Foundation.

## Copyright

All content is the property of the respective authors or their employers. For
more information regarding authorship of content, please consult the listed
source code repository logs.

## Declared Project Licenses

This program and the accompanying materials are made available under the terms
of the Apache License, Version 2.0 which is available at
https://www.apache.org/licenses/LICENSE-2.0.

SPDX-License-Identifier: Apache-2.0

## Source Code

The project maintains the following source code repositories:

* [The specification repository](https://github.com/jakartaee/validation-spec)
* [The API repository](https://github.com/jakartaee/validation)
* [The TCK repository](https://github.com/jakartaee/validation-tck)

## Third-party Content

This project leverages the following third party content.

Test dependencies:

 * [TestNG](https://github.com/cbeust/testng) - Apache License 2.0
 * [JCommander](https://github.com/cbeust/jcommander) - Apache License 2.0
 * [SnakeYAML](https://bitbucket.org/asomov/snakeyaml/src) - Apache License 2.0
````

### U017: JBoss Logging 3.6.3.Final

Applies to:

- `jboss-logging-3.6.3.Final.jar`

Upstream text: [jboss](https://raw.githubusercontent.com/jboss-logging/jboss-logging/v3.6.3.Final/LICENSE.txt).

License: Apache-2.0; complete standard text in E001.

### U018: JTokkit 1.1.0

Applies to:

- `jtokkit-1.1.0.jar`

Upstream text: [jtokkit](https://raw.githubusercontent.com/knuddelsgmbh/jtokkit/1.1.0/LICENSE).


````text
MIT License

Copyright (c) 2023 Knuddels, Philip Müller

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
````

### U019: StringTemplate 4.3.4

Applies to:

- `ST4-4.3.4.jar`

Additional copyrights in the published runtime sources: `Copyright (c) 2011 Terence Parr`, `Copyright (c) 2012 Terence Parr`, and `Copyright (c) 2012 Sam Harwell`.


Upstream text: [ST4](https://raw.githubusercontent.com/antlr/stringtemplate4/ST4-4.3.4/LICENSE.txt).


````text
[The "BSD license"]
Copyright (c) 2011-2022 Terence Parr
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

 1. Redistributions of source code must retain the above copyright
    notice, this list of conditions and the following disclaimer.
 2. Redistributions in binary form must reproduce the above copyright
    notice, this list of conditions and the following disclaimer in the
    documentation and/or other materials provided with the distribution.
 3. The name of the author may not be used to endorse or promote products
    derived from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE AUTHOR ``AS IS'' AND ANY EXPRESS OR
IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY DIRECT, INDIRECT,
INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF
THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
````

### U020: ITU 1.14.0

Applies to:

- `itu-1.14.0.jar`

Upstream text: [itu](https://raw.githubusercontent.com/ethlo/itu/v1.14.0/LICENSE).

License: Apache-2.0; complete standard text in E001.

### U021: Arconia 0.33.0

`arconia-core-annotations-0.33.0.jar` and `arconia-data-jdbc-sqlite-0.33.0.jar`
are licensed under Apache-2.0. See the [upstream license](https://github.com/arconia-io/arconia/blob/v0.33.0/LICENSE)
and the full Apache License in [E001](#e001-license).

### U022: HikariCP 7.0.2

`HikariCP-7.0.2.jar` is licensed under Apache-2.0. See the
[upstream license](https://github.com/brettwooldridge/HikariCP/blob/HikariCP-7.0.2/LICENSE)
and the full Apache License in [E001](#e001-license).
