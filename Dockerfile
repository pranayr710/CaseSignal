FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn --batch-mode --no-transfer-progress -DskipTests package

FROM eclipse-temurin:17-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 casesignal \
    && useradd --uid 10001 --gid casesignal --no-create-home casesignal \
    && mkdir -p /app/var && chown -R casesignal:casesignal /app
WORKDIR /app
COPY --from=build --chown=casesignal:casesignal /build/target/casesignal.jar /app/casesignal.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/casesignal.jar"]
CMD ["serve", "--host", "0.0.0.0", "--port", "8080", "--data", "/app/var", "--local-container", "true"]
