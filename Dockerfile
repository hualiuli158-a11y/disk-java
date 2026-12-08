# 多阶段构建 Dockerfile，通过 --build-arg MODULE=disk-core 或 MODULE=disk-gateway 构建对应镜像
FROM maven:3.9.9-eclipse-temurin-21 AS builder
ARG MODULE=disk-core
WORKDIR /workspace

COPY pom.xml .
COPY disk-common/pom.xml disk-common/
COPY disk-storage-grpc/pom.xml disk-storage-grpc/
COPY disk-core/pom.xml disk-core/
COPY disk-gateway/pom.xml disk-gateway/
COPY disk-common/src disk-common/src
COPY disk-storage-grpc/src disk-storage-grpc/src
COPY disk-core/src disk-core/src
COPY disk-gateway/src disk-gateway/src

RUN mvn -pl ${MODULE} -am clean package -DskipTests

FROM eclipse-temurin:21-jre-alpine
ARG MODULE=disk-core
WORKDIR /app

COPY --from=builder /workspace/${MODULE}/target/${MODULE}-*.jar /app/app.jar

ENV JAVA_OPTS="-XX:+UseG1GC -XX:MaxRAMPercentage=75.0 -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/tmp/heapdump.hprof"
ENTRYPOINT ["sh", "-c", "java ${JAVA_OPTS} -jar /app/app.jar"]
