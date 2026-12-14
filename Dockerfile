# Builds a process of ncpeh-demo as a native executable from the jars that Maven built, and packages it in an image
# from scratch. MODULE is the module of the process: api, sources, portal or treatment. Build the jars first, as Maven
# gets the backend libraries from GitHub Packages with your token (see the README), then the image from the repository
# root:
#
#   mvn package -DskipTests
#   docker build --build-arg MODULE=portal -t ncpeh-portal .
#
# compose.yaml builds them all. The API runs on the JVM instead, from the target jvm (see below).

# GraalVM Community 25 (multi-arch index digest), the Java version the backend libraries target.
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3-ol10@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS build

ARG MODULE
WORKDIR /src
COPY ${MODULE}/target/ncpeh-${MODULE}.jar ${MODULE}/target/
COPY ${MODULE}/target/lib ${MODULE}/target/lib

# NATIVE_IMAGE_OPTS passes extra options to native-image. CI sets it to -Ob (quick build mode), which builds faster
# but optimizes less, as it only checks that the images run.
ARG NATIVE_IMAGE_OPTS=

# --static-nolibc links everything but glibc statically, which works on both amd64 and arm64 (fully static musl
# builds are only available for amd64). glibc and the dynamic loader are therefore copied into the image below.
# Native executables run their shutdown hooks on SIGTERM, also when running as PID 1.
RUN test -n "${MODULE}" \
 && mkdir -p /rootfs \
 && native-image \
      ${NATIVE_IMAGE_OPTS} \
      --static-nolibc \
      -march=compatibility \
      -o /rootfs/process \
      -jar ${MODULE}/target/ncpeh-${MODULE}.jar \
 && ldd /rootfs/process | grep -o '/[^ ]*' | xargs -I{} cp --parents -L {} /rootfs \
 && mkdir -m 1777 /rootfs/tmp

# The API on the JVM, as HAPI FHIR, which validates the summaries, fails in a native executable without reachability
# metadata for its model classes, messages and the FHIR packages it loads from the classpath, which it doesn't ship.
# Eclipse Temurin 25 JRE (multi-arch index digest).
FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd AS jvm
ARG MODULE
COPY ${MODULE}/target/ncpeh-${MODULE}.jar /app/process.jar
COPY ${MODULE}/target/lib /app/lib
USER 65532:65532
EXPOSE 8080
# Netty loads its native transports, which Java 25 warns of unless allowed
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/process.jar"]

FROM scratch
COPY --from=build /rootfs /
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/process"]
