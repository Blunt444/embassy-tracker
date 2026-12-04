FROM mcr.microsoft.com/playwright/java:v1.65.1-noble

WORKDIR /app
COPY pom.xml .
COPY src ./src

RUN mvn -B compile dependency:copy-dependencies -DoutputDirectory=target/lib

EXPOSE 10000
CMD ["java", "-Xmx64m", "-XX:MaxMetaspaceSize=48m", "-XX:ReservedCodeCacheSize=24m", "-XX:TieredStopAtLevel=1", "-Xss256k", "-XX:+UseSerialGC", "-XX:MaxDirectMemorySize=16m", "-cp", "target/classes:target/lib/*", "com.example.Main"]