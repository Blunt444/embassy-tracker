FROM mcr.microsoft.com/playwright/java:v1.65.1-noble

WORKDIR /app
COPY pom.xml .
COPY src ./src

RUN mvn -B compile dependency:copy-dependencies -DoutputDirectory=target/lib

EXPOSE 10000
CMD ["java", "-Xmx192m", "-cp", "target/classes:target/lib/*", "com.example.Main"]