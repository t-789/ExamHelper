FROM eclipse-temurin:21-jre

WORKDIR /app
COPY target/examhelper-0.1.0.jar app.jar

ENV SERVER_PORT=8080 \
    EXAMHELPER_DATA_DIR=/app/data

EXPOSE 8080
VOLUME ["/app/data"]

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]