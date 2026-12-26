# Stage 1: Build Spring Boot executable jar with Maven & JDK 21
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /workspace

COPY pom.xml settings-mirror.xml ./
RUN mvn -B -s settings-mirror.xml dependency:go-offline || true

COPY src ./src
RUN mvn -B -s settings-mirror.xml clean package -DskipTests

# Stage 2: Lightweight JRE 21 runtime
FROM eclipse-temurin:21-jre

WORKDIR /app

ENV TZ=Asia/Shanghai \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0"

RUN mkdir -p /app/data/uploads /tmp/sreleaf-onnx-cache

COPY --from=build /workspace/target/sreleaf-backend-*.jar /app/app.jar

EXPOSE 8080

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
