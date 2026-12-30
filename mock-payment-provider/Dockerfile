FROM eclipse-temurin:21-jdk-alpine AS build

WORKDIR /workspace
COPY . .
RUN ./mvnw -B -pl mock-payment-provider -am -DskipTests package

FROM eclipse-temurin:21-jre-alpine

RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY --from=build --chown=10001:10001 \
    /workspace/mock-payment-provider/target/mock-payment-provider-0.1.0-SNAPSHOT.jar /app/app.jar
USER 10001:10001

EXPOSE 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
