FROM public.ecr.aws/docker/library/maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src

# Use Aliyun mirror for Maven Central.
# Reason: from some networks (notably Iran), repo.maven.apache.org fails with
# "Remote host terminated the handshake" / "SSL peer shut down incorrectly".
# Aliyun mirrors Maven Central 1:1 and is reachable from those networks.
# See .mvn-settings.xml for the mirror definition.
COPY .mvn-settings.xml /root/.m2/settings.xml

COPY pom.xml ./
COPY src ./src
# Retry transient mirror/network errors (Iran-friendly mirror chain in settings.xml).
RUN mvn -B -U package -DskipTests \
    -Dmaven.wagon.http.retryHandler.count=5 \
    -Daether.connector.resumeDownloads=true \
    -Daether.connector.http.reuseConnections=false

# Official Apache Kafka image, republished to GHCR by the release workflow.
# The default Docker build target remains the application runtime below.
FROM apache/kafka:4.4.0 AS kafka

# Work around the Java4Shell issue affecting the JRE bundled in the Kafka 4.4.0
# JVM image, as recommended by the Apache Kafka project.
ENV KAFKA_OPTS="-XX:-UseBASE64Intrinsics"

FROM public.ecr.aws/docker/library/eclipse-temurin:17-jre AS runtime
WORKDIR /app
ADD https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.34.0/opentelemetry-javaagent.jar /otel/agent.jar
RUN chmod 0444 /otel/agent.jar
# نام jar با finalName در pom.xml هماهنگ است (s3-payment-service)
COPY --from=build /src/target/s3-payment-service.jar ./app.jar
ENV JAVA_TOOL_OPTIONS="-javaagent:/otel/agent.jar"
ENV SERVER_ADDRESS=0.0.0.0
USER 10001:10001
# پورت پیش‌فرض S3 طبق GEN-15
EXPOSE 8083

ENTRYPOINT ["java", "-jar", "app.jar"]
