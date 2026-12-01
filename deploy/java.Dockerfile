FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY java-client/pom.xml ./pom.xml
COPY java-client/src/main/ ./src/main/
RUN --mount=type=cache,target=/root/.m2 \
    --mount=type=secret,id=maven_settings \
    if [ -f /run/secrets/maven_settings ]; then \
      mvn -B -s /run/secrets/maven_settings -DskipTests package; \
    else mvn -B -DskipTests package; fi

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 papertrace \
    && useradd --uid 10001 --gid 10001 --no-create-home papertrace \
    && mkdir -p /var/lib/papertrace \
    && chown 10001:10001 /var/lib/papertrace
WORKDIR /app
COPY --from=build /build/target/papertrace-business-0.1.0-SNAPSHOT.jar ./papertrace.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/papertrace.jar"]
