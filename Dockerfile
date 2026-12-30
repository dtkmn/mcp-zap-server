# Build stage
FROM --platform=$BUILDPLATFORM gradle:9.9.4-jdk25@sha256:252142bf1c383d09281569bafad41e4cd4e5bb1e08f275fe3e735adb761e20e4 AS builder
WORKDIR /usr/src/app
# Keep downloaded artifacts in an exportable layer outside the Gradle image's cache volume.
ENV GRADLE_USER_HOME=/tmp/gradle-home
COPY build.gradle settings.gradle gradle.properties ./
COPY gradle ./gradle
# Gradle configures the add-on too; verify pinned add-on dependencies before offline compilation.
COPY zap-addon/build.gradle ./zap-addon/
# Generate the embedded dependency inventory and cache its JARs before source changes invalidate compilation.
RUN gradle --no-daemon :cyclonedxBom :zap-addon:verifyZapApi

COPY src/main ./src/main
COPY zap-addon/src ./zap-addon/src
RUN --network=none gradle --no-daemon --offline :bootJar :zap-addon:jar -x test && \
    boot_jars="$(find build/libs -maxdepth 1 -type f -name '*.jar' \
      ! -name '*-plain.jar' \
      ! -name '*-enterprise-extension.jar' \
      ! -name '*-sample-policy-metadata-extension.jar' \
      ! -name 'mcp-zap-extension-api-*.jar' | sort)" && \
    boot_jar_count="$(printf '%s\n' "${boot_jars}" | sed '/^$/d' | wc -l | tr -d ' ')" && \
    if [ "${boot_jar_count}" != "1" ]; then \
      echo "Expected exactly one executable application JAR, found ${boot_jar_count}: ${boot_jars}" >&2; \
      exit 1; \
    fi && \
    cp "${boot_jars}" /tmp/app.jar && \
    addon_archives="$(find zap-addon/build/libs -maxdepth 1 -type f -name 'mcpzap-*.zap' | sort)" && \
    addon_count="$(printf '%s\n' "${addon_archives}" | sed '/^$/d' | wc -l | tr -d ' ')" && \
    if [ "${addon_count}" != "1" ]; then \
      echo "Expected exactly one companion .zap archive, found ${addon_count}: ${addon_archives}" >&2; \
      exit 1; \
    fi && \
    mkdir -p /tmp/mcpzap /tmp/runtime-layout/zap/wrk /tmp/runtime-layout/home/app && \
    cp "${addon_archives}" /tmp/mcpzap/ && \
    chmod 0755 /tmp/mcpzap && \
    chmod 0444 /tmp/mcpzap/mcpzap-*.zap

# The signed multi-architecture runtime index is kept literal so Dependabot can
# update its digest. This stage also supplies the canonical distroless passwd
# and group files to the healthcheck builder. Dependabot cannot rename this
# repository when the next Debian generation lands; that migration is manual.
FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca AS runtime-base

# Build a shell-free, statically linked HTTP health probe for the target image architecture.
FROM --platform=$BUILDPLATFORM golang:1.27.3-alpine3.23@sha256:5d5113301ffcac84e2bfb20c42648803fecaea6789c89bb9b66884e18cbb30a7 AS healthcheck-builder
ARG TARGETOS
ARG TARGETARCH
WORKDIR /src/healthcheck
COPY tools/healthcheck/ ./
RUN test -n "${TARGETOS}" && \
    test -n "${TARGETARCH}" && \
    CGO_ENABLED=0 GOOS="${TARGETOS}" GOARCH="${TARGETARCH}" \
      go build -mod=readonly -trimpath -buildvcs=false \
      -ldflags="-s -w -buildid=" \
      -o /out/http-healthcheck .

# Preserve the named UID/GID 1000 identity from the previous image. Distroless
# defaults to UID 65532 and otherwise reports Java user.name as "?" for UID 1000.
COPY --from=runtime-base /etc/passwd /out/passwd
COPY --from=runtime-base /etc/group /out/group
RUN printf 'app:x:1000:1000:Application user:/home/app:/sbin/nologin\n' >> /out/passwd && \
    printf 'app:x:1000:\n' >> /out/group

# Runtime stage
FROM runtime-base
LABEL io.modelcontextprotocol.server.name="io.github.dtkmn/mcp-zap-server"
ENV HOME=/home/app
COPY --from=healthcheck-builder /out/passwd /etc/passwd
COPY --from=healthcheck-builder /out/group /etc/group
COPY --from=builder /tmp/runtime-layout/home/app /home/app
COPY --chown=1000:1000 --from=builder /tmp/runtime-layout/zap/wrk /zap/wrk
WORKDIR /app
COPY --chmod=0444 --from=builder /tmp/app.jar ./app.jar
COPY --from=builder /tmp/mcpzap /opt/mcpzap
COPY --chmod=0555 --from=healthcheck-builder /out/http-healthcheck /usr/local/bin/http-healthcheck
USER 1000:1000
EXPOSE 7456
HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=3 \
  CMD ["/usr/local/bin/http-healthcheck", "http://127.0.0.1:7456/actuator/health"]
ENTRYPOINT ["/usr/bin/java", "-Dspring.ai.mcp.server.type=sync", "-jar", "/app/app.jar"]
