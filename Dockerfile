# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21 AS backend-build
WORKDIR /build
COPY deploy/maven-settings.xml /build-settings.xml
COPY deploy/maven-build.sh /maven-build.sh
COPY pom.xml ./
COPY src ./src
# Local MCP credentials/config are excluded from the build context.
COPY deploy/mcp-servers.prod.json ./src/main/resources/mcp-servers.json
RUN --mount=type=cache,id=fei-maven-repository,target=/root/.m2,sharing=locked sh /maven-build.sh

FROM maven:3.9-eclipse-temurin-21 AS mcp-build
WORKDIR /build
COPY deploy/maven-settings.xml /build-settings.xml
COPY deploy/maven-build.sh /maven-build.sh
COPY image-search-mcp-server/pom.xml ./
COPY image-search-mcp-server/src ./src
RUN --mount=type=cache,id=fei-maven-repository,target=/root/.m2,sharing=locked sh /maven-build.sh

FROM eclipse-temurin:21-jre-noble AS runtime
RUN set -eu; \
    for source in /etc/apt/sources.list /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do \
        if [ -f "$source" ]; then \
            sed -i -e 's|http://archive.ubuntu.com/ubuntu|https://archive.ubuntu.com/ubuntu|g' \
                -e 's|http://security.ubuntu.com/ubuntu|https://security.ubuntu.com/ubuntu|g' "$source"; \
        fi; \
    done; \
    apt-get -o Acquire::Retries=5 -o APT::Update::Error-Mode=any update \
    && apt-get -o Acquire::Retries=5 install -y --no-install-recommends fonts-arphic-uming curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid app --create-home app \
    && mkdir -p /app/data /opt/mcp \
    && chown -R app:app /app /opt/mcp
WORKDIR /app
COPY --from=backend-build --chown=app:app /build/target/fei-ai-agent-0.0.1-SNAPSHOT.jar /app/app.jar
COPY --from=mcp-build --chown=app:app /build/target/image-search-mcp-server-0.0.1-SNAPSHOT.jar /opt/mcp/image-search.jar
COPY --chmod=755 deploy/entrypoint.sh /app/entrypoint.sh
ENV SPRING_PROFILES_ACTIVE=prod \
    SERVER_PORT=8123 \
    FILE_STORAGE_DIR=/app/data \
    PDF_FONT_PATH=/usr/share/fonts/truetype/arphic/uming.ttc,0 \
    MCP_ENABLED=false \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=55.0 -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
USER app
EXPOSE 8123
HEALTHCHECK --start-period=180s --interval=30s --timeout=5s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${SERVER_PORT}/api/health" || exit 1
ENTRYPOINT ["/app/entrypoint.sh"]
