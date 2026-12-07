# syntax=docker/dockerfile:1
# Build context: the repository root (Maven reactor; the event schemas live in libs/events/schema).
#   docker build -f services/notification/Dockerfile .
# Pinned by digest: maven:3.9-eclipse-temurin-21 and eclipse-temurin:21-jre-alpine (has wget for the healthcheck).
ARG BUILD_IMAGE=maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320
ARG RUN_IMAGE=eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

FROM ${BUILD_IMAGE} AS build
WORKDIR /src
# Every module POM first, so dependencies are cached until a POM changes. These layers are the
# same in the three service Dockerfiles and are therefore built once.
COPY pom.xml ./
COPY libs/events/java/pom.xml libs/events/java/
COPY libs/platform/java/pom.xml libs/platform/java/
COPY services/booking/pom.xml services/booking/
COPY services/payment/pom.xml services/payment/
COPY services/notification/pom.xml services/notification/
RUN mvn -B -q dependency:go-offline
COPY libs/events/schema/ libs/events/schema/
COPY libs/events/java/src/ libs/events/java/src/
COPY libs/platform/java/src/ libs/platform/java/src/
COPY services/notification/src/ services/notification/src/
RUN mvn -B -q -pl services/notification -am package -Dmaven.test.skip=true

FROM ${RUN_IMAGE}
RUN addgroup -S -g 10001 app && adduser -S -D -H -u 10001 -G app app
COPY --from=build /src/services/notification/target/app.jar /app/app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
