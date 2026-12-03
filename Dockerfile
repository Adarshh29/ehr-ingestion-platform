# syntax=docker/dockerfile:1
FROM maven:3.9.11-eclipse-temurin-21-alpine@sha256:922927df2c662cdd47ddb116443d6bec4696cfae3de1a0ddac8fcc7b87ce61ae AS build
WORKDIR /workspace
ARG SERVICE_MODULE
COPY pom.xml ./
COPY platform-common ./platform-common
COPY intake-service ./intake-service
COPY normalization-service ./normalization-service
COPY system-tests/pom.xml ./system-tests/pom.xml
RUN test "$SERVICE_MODULE" = intake-service || test "$SERVICE_MODULE" = normalization-service
RUN --mount=type=cache,target=/root/.m2,sharing=locked mvn -B -ntp -pl "$SERVICE_MODULE" -am -DskipTests package \
    && cp "$SERVICE_MODULE/target/$SERVICE_MODULE-1.0.0-SNAPSHOT.jar" /application.jar

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build --chown=app:app /application.jar ./application.jar
USER app
EXPOSE 8080 8081
ENTRYPOINT ["java", "-jar", "/app/application.jar"]
