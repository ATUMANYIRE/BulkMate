# syntax=docker/dockerfile:1
# ---- build ---------------------------------------------------------------------------------------------------------
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew --no-daemon -q dependencies > /dev/null 2>&1 || true
COPY src src
RUN ./gradlew --no-daemon -q bootJar -x test

# ---- runtime -------------------------------------------------------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S bulkmate && adduser -S -G bulkmate -H -s /sbin/nologin bulkmate
WORKDIR /app
COPY --from=build /workspace/build/libs/bulkmate.jar app.jar
USER bulkmate
EXPOSE 8080
# SIGTERM (the default stop signal) reaches the JVM because ENTRYPOINT uses exec; the app drains requests and outbox work within ~45 s.
STOPSIGNAL SIGTERM
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=5 \
  CMD wget -qO- http://127.0.0.1:8080/actuator/health/liveness | grep -q '"UP"' || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
