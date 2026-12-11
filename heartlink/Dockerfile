FROM maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237 AS build
WORKDIR /src
COPY pom.xml ./
COPY src/main/ src/main/
RUN mvn -B -ntp -Dmaven.test.skip=true package \
    && cp target/heartlink-*.jar /tmp/app.jar

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

WORKDIR /app

COPY --from=build /tmp/app.jar app.jar

ARG IMAGE_REVISION=unknown
LABEL org.opencontainers.image.revision=$IMAGE_REVISION

USER 10001:10001

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
