# MedSignal images. One file, three stages:
#   build     compiles the pipeline and app assembly jars with sbt
#   pipeline  the pipeline jar on the Spark image (docker compose target "pipeline")
#   app       the web application on a JRE image (docker compose target "app")
#
# The build context is the repository root; docker/Dockerfile.dockerignore keeps it to the few
# folders named below, so the data folder is never sent to the builder.

ARG JDK_IMAGE=eclipse-temurin:21.0.13_9-jdk-jammy
ARG JRE_IMAGE=eclipse-temurin:21.0.13_9-jre-jammy
# Spark 4.0.5, Scala 2.13, Java 21: the versions in build.sbt
ARG SPARK_IMAGE=apache/spark:4.0.5-scala2.13-java21-ubuntu

# ---------------------------------------------------------------- build
FROM ${JDK_IMAGE} AS build

ARG SBT_VERSION=1.13.1
RUN set -eu; \
    base="https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}"; \
    curl -fsSL "${base}/sbt-${SBT_VERSION}.tgz" -o /tmp/sbt.tgz; \
    curl -fsSL "${base}/sbt-${SBT_VERSION}.tgz.sha256" -o /tmp/sbt.tgz.sha256; \
    echo "$(awk '{print $1}' /tmp/sbt.tgz.sha256)  /tmp/sbt.tgz" | sha256sum -c -; \
    tar -xzf /tmp/sbt.tgz -C /opt; \
    rm /tmp/sbt.tgz /tmp/sbt.tgz.sha256
ENV PATH="/opt/sbt/bin:${PATH}" \
    SBT_OPTS="-Xmx2g"

WORKDIR /src
COPY build.sbt ./
COPY project/build.properties project/plugins.sbt project/
COPY pipeline/src/main pipeline/src/main
COPY app/src/main app/src/main

# Tests are not run here (assembly / test is empty in build.sbt); CI runs them.
# The cache mounts keep the downloaded libraries between builds.
RUN --mount=type=cache,target=/root/.cache/coursier \
    --mount=type=cache,target=/root/.ivy2 \
    --mount=type=cache,target=/root/.sbt \
    set -eu; \
    sbt -batch -Dsbt.color=false -Dsbt.supershell=false pipeline/assembly app/assembly; \
    mkdir /out; \
    cp pipeline/target/scala-2.13/medsignal-pipeline-assembly-*.jar /out/medsignal-pipeline.jar; \
    cp app/target/scala-3*/medsignal-app-assembly-*.jar /out/medsignal-app.jar

# ---------------------------------------------------------------- pipeline
FROM ${SPARK_IMAGE} AS pipeline

# The pipeline writes Delta tables into the mounted data folder, so it runs as the owner of that
# folder on the host (1000 is the first user of a Linux or WSL installation).
ARG MEDSIGNAL_UID=1000
ARG MEDSIGNAL_GID=1000

USER root
RUN set -eu; \
    getent group "${MEDSIGNAL_GID}" >/dev/null || groupadd --gid "${MEDSIGNAL_GID}" medsignal; \
    getent passwd "${MEDSIGNAL_UID}" >/dev/null || \
      useradd --uid "${MEDSIGNAL_UID}" --gid "${MEDSIGNAL_GID}" --create-home --shell /bin/bash medsignal; \
    mkdir -p /data /work; \
    chown "${MEDSIGNAL_UID}:${MEDSIGNAL_GID}" /data /work

COPY --from=build /out/medsignal-pipeline.jar /opt/medsignal/medsignal-pipeline.jar
# The committed reference files, copied into an empty data folder on first start
COPY data/reference /opt/medsignal/reference
COPY docker/pipeline/log4j2.properties /opt/spark/conf/log4j2.properties
COPY --chmod=755 docker/pipeline/run.sh /opt/medsignal/run.sh

USER ${MEDSIGNAL_UID}:${MEDSIGNAL_GID}
WORKDIR /work
ENV MEDSIGNAL_DATA_DIR=/data
ENTRYPOINT ["/opt/medsignal/run.sh"]
CMD ["stages", "raw.formulary", "publish.serving"]

# ---------------------------------------------------------------- app
FROM ${JRE_IMAGE} AS app

RUN set -eu; \
    groupadd --system medsignal; \
    useradd --system --gid medsignal --no-create-home medsignal

COPY --from=build /out/medsignal-app.jar /opt/medsignal/medsignal-app.jar

USER medsignal
WORKDIR /opt/medsignal
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "/opt/medsignal/medsignal-app.jar", "medsignal.api.Main"]
