FROM node:24-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
RUN npx ng build

FROM eclipse-temurin:25-jdk AS build
WORKDIR /app
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN sh mvnw -q dependency:go-offline
COPY src src
COPY --from=web /web/dist/web/browser src/main/resources/static
RUN sh mvnw -q package -DskipTests

FROM eclipse-temurin:25-jre
COPY --from=build /app/target/paisa-match-0.0.1-SNAPSHOT.jar /app.jar
EXPOSE 8105
CMD ["java", "-jar", "/app.jar"]
