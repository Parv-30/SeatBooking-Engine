FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY ledger-service/pom.xml ledger-service/pom.xml
COPY gateway-simulator/pom.xml gateway-simulator/pom.xml
RUN mvn -q -pl gateway-simulator -am dependency:go-offline
COPY gateway-simulator gateway-simulator
RUN mvn -q -pl gateway-simulator -am package -DskipTests

FROM eclipse-temurin:21-jre-alpine
# Alpine fixes that the base image does not carry yet (Trivy HIGH: CVE-2026-140044 busybox,
# CVE-2026-107494 and CVE-2026-124709 openssl). Remove this line once the base image ships
# busybox >= 1.37.0-r32 and openssl >= 3.5.10-r0.
RUN apk upgrade --no-cache busybox busybox-binsh ssl_client libcrypto3 libssl3 openssl
WORKDIR /app
COPY --from=build /workspace/gateway-simulator/target/gateway-simulator-*.jar app.jar
# 8084 internal (service key), 8085 public (card tokenization only).
EXPOSE 8084 8085
ENTRYPOINT ["java", "-jar", "app.jar"]
