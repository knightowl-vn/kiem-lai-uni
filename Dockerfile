# ==============================================================================
# KiemLai Universe — Production Java 25 Hosted Web Container (WEB_ONLY)
# Multi-stage build: Temurin 25 JDK builder -> non-root Temurin 25 JRE runtime
# ==============================================================================

FROM eclipse-temurin:25-jdk-jammy AS builder
WORKDIR /workspace

# Cache Maven Wrapper & dependencies before copying full source tree
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -DskipTests dependency:go-offline

COPY src/ src/
RUN ./mvnw -B -DskipTests package \
    && cp target/KiemLai-*.jar /workspace/app.jar \
    && ! jar tf /workspace/app.jar | grep -q 'spring-boot-devtools'

FROM eclipse-temurin:25-jre-jammy AS runtime

# Install minimal runtime tools: ffmpeg/ffprobe for Web-side Narration MP3 assembly & curl for healthchecks
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl ffmpeg \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 kiemlai \
    && useradd --system --uid 10001 --gid kiemlai --home-dir /app --shell /usr/sbin/nologin kiemlai

WORKDIR /app
COPY --from=builder --chown=kiemlai:kiemlai /workspace/app.jar /app/kiemlai-web.jar
COPY --chown=kiemlai:kiemlai deploy/web-docker-entrypoint.sh /app/entrypoint.sh
RUN chmod 0755 /app/entrypoint.sh && mkdir -p /app/truststore && chown -R kiemlai:kiemlai /app/truststore

USER kiemlai:kiemlai

ENV SPRING_PROFILES_ACTIVE=prod,web-only \
    SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=8080 \
    JAVA_OPTS="-Xms256m -Xmx768m -XX:+UseCompactObjectHeaders -XX:+ExitOnOutOfMemoryError"

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${SERVER_PORT:-8080}/login" >/dev/null || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]
