ARG JAVA_VERSION=17
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /SootInterface
COPY SootInterface/ ./
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:${JAVA_VERSION}-jdk
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /SootInterface
COPY --from=build /SootInterface/target/SootInterface-1.0-SNAPSHOT-jar-with-dependencies.jar /SootInterface/soot-interface.jar
COPY run_soot.py /SootInterface/run_soot.py
ENTRYPOINT ["python3", "/SootInterface/run_soot.py"]
