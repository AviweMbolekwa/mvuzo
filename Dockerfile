# Build
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package && cp target/mvuzo-*.jar /src/app.jar

# Run
FROM eclipse-temurin:21-jre
RUN useradd --system --no-create-home mvuzo
WORKDIR /app
COPY --from=build /src/app.jar app.jar
USER mvuzo
# Small machines: keep the heap inside the container's memory and go easy on the CPU
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k"
ENV SPRING_PROFILES_ACTIVE=public-demo
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
