# ---- Stage 1: build the jar (needs Maven + JDK) ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -q dependency:go-offline          # cache dependencies in their own layer
COPY src ./src
RUN mvn -q package -DskipTests            # tests run in CI / mvn test, not inside the image build

# ---- Stage 2: run it (only a JRE, much smaller image) ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/inventory-*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
