# ============================================================
# Gying Movie Backend - Multi-stage Docker Build
# ============================================================
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn package -DskipTests -B
RUN java -Djarmode=tools -jar target/movie-backend-*.jar extract --destination /app/extracted

# Runtime stage
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
RUN addgroup -S -g 10001 gying && adduser -S -D -u 10001 -G gying gying \
    && mkdir -p /app/logs /app/data && chown -R gying:gying /app

COPY --from=build --chown=gying:gying /app/extracted/ ./

USER gying
EXPOSE 8880

# JVM tuning for container environments
ENV TZ="Asia/Shanghai"
ENV JAVA_OPTS="-Duser.timezone=Asia/Shanghai -Xms128m -Xmx512m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:ActiveProcessorCount=4 -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:G1PeriodicGCInterval=300000 -XX:+G1PeriodicGCInvokesConcurrent -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar movie-backend-0.0.1-SNAPSHOT.jar --spring.profiles.active=prod"]
