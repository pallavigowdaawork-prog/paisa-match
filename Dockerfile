FROM node:24-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
RUN npx ng build

FROM maven:3.10-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml ./
RUN mvn -q dependency:go-offline
COPY src src
COPY --from=web /web/dist/web/browser src/main/resources/static
RUN mvn -q package -DskipTests

FROM eclipse-temurin:21-jre
COPY --from=build /app/target/paisa-match-0.0.1-SNAPSHOT.jar /app.jar
EXPOSE 8105
CMD ["java", "-jar", "/app.jar"]
