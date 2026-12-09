# Both base images are pinned by digest, the same ones the SeatFlow Java services use.
ARG BUILD_IMAGE=maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320
ARG RUN_IMAGE=eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

FROM ${BUILD_IMAGE} AS build
WORKDIR /workspace
COPY pom.xml .
COPY ledger-service/pom.xml ledger-service/pom.xml
COPY gateway-simulator/pom.xml gateway-simulator/pom.xml
RUN mvn -q -pl gateway-simulator -am dependency:go-offline
COPY gateway-simulator gateway-simulator
RUN mvn -q -pl gateway-simulator -am package -DskipTests

FROM ${RUN_IMAGE}
# The pinned base ships sqlite-libs 3.53.4 (3 HIGH CVEs, fixed in 3.54.1): upgrade only that package.
RUN apk upgrade --no-cache sqlite-libs
# Alpine fixes that the base image does not carry yet (Trivy HIGH: CVE-2026-140044 busybox,
# CVE-2026-107494 and CVE-2026-124709 openssl). Remove this line once the base image ships
# busybox >= 1.37.0-r32 and openssl >= 3.5.10-r0.
RUN apk upgrade --no-cache busybox busybox-binsh ssl_client libcrypto3 libssl3 openssl
RUN addgroup -S -g 10001 app && adduser -S -D -H -u 10001 -G app app
WORKDIR /app
COPY --from=build /workspace/gateway-simulator/target/gateway-simulator-*.jar app.jar
# 8084 internal (service key), 8085 public (card tokenization only).
EXPOSE 8084 8085
USER 10001:10001
ENTRYPOINT ["java", "-jar", "app.jar"]
