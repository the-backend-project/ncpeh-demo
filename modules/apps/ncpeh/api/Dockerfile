# Builds the API of the contact point as a native executable from the jars that Maven built, and packages it in an
# image from scratch. Build the jars first, as Maven gets the backend libraries from GitHub Packages with your token
# (see the README), then the image from the repository root:
#
#   mvn package -DskipTests
#   docker build -f modules/apps/ncpeh/api/Dockerfile -t ncpeh-api .
#
# compose.yaml builds it with the images of the other processes.
#
# HAPI FHIR, which validates the summaries, ships no reachability metadata. The domain module carries it: a Feature
# that registers the FHIR model for reflection, and the rest in META-INF/native-image. The FHIR model and packages make
# the build slower and the executable larger than the other processes'.

# GraalVM Community 25 (multi-arch index digest), the Java version the backend libraries target.
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3-ol10@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS build

WORKDIR /src
COPY modules/apps/ncpeh/api/target/ncpeh-api.jar modules/apps/ncpeh/api/target/
COPY modules/apps/ncpeh/api/target/lib modules/apps/ncpeh/api/target/lib

# NATIVE_IMAGE_OPTS passes extra options to native-image. The build of pull requests and main sets it to -Ob (quick
# build mode), which builds faster but optimizes less, as it only checks that the images run. A release doesn't.
ARG NATIVE_IMAGE_OPTS=

# --static-nolibc links everything but glibc statically, which works on both amd64 and arm64 (fully static musl
# builds are only available for amd64). glibc and the dynamic loader are therefore copied into the image below.
# Native executables run their shutdown hooks on SIGTERM, also when running as PID 1.
RUN mkdir -p /rootfs \
 && native-image \
      ${NATIVE_IMAGE_OPTS} \
      --static-nolibc \
      -march=compatibility \
      -o /rootfs/ncpeh-api \
      -jar modules/apps/ncpeh/api/target/ncpeh-api.jar \
 && ldd /rootfs/ncpeh-api | grep -o '/[^ ]*' | xargs -I{} cp --parents -L {} /rootfs \
 && mkdir -m 1777 /rootfs/tmp

FROM scratch
COPY --from=build /rootfs /
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/ncpeh-api"]
