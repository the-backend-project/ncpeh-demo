# Packages the API of the contact point in an image that runs it on the JVM, from the jars that Maven built. Build the
# jars first, as Maven gets the backend libraries from GitHub Packages with your token (see the README), then the image
# from the repository root:
#
#   mvn package -DskipTests
#   docker build -f modules/apps/ncpeh/api/Dockerfile -t ncpeh-api .
#
# compose.yaml builds it with the images of the other processes.
#
# The API runs on the JVM, not as a native executable as the other processes, as HAPI FHIR, which validates the
# summaries, fails in a native executable without reachability metadata for its model classes, messages and the FHIR
# packages it loads from the classpath, which it doesn't ship.

# Eclipse Temurin 25 JRE (multi-arch index digest).
FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
COPY modules/apps/ncpeh/api/target/ncpeh-api.jar /app/ncpeh-api.jar
COPY modules/apps/ncpeh/api/target/lib /app/lib
USER 65532:65532
EXPOSE 8080
# Netty loads its native transports, which Java 25 warns of unless allowed
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/ncpeh-api.jar"]
