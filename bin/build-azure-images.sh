#!/bin/sh
# Builds the images the deployment to Azure (modules/tools/deploy) deploys, for linux/amd64, which Azure Functions runs:
# the four processes, from the jars that Maven built, and the identity provider, from the main branch of the backend
# repository, as compose.yaml does. They are tagged amd64, e.g. ncpeh-api:amd64, the defaults of the stack
# configuration, so that they don't replace the images compose.yaml builds for the local platform. Run from the
# repository root after `mvn package -DskipTests`. See "Deploying to Azure" in the README.
#
# On an arm64 machine, such as a Mac with Apple Silicon, the native images are built under emulation, which takes
# long, the API's in particular. Building on an amd64 machine avoids that. NATIVE_IMAGE_OPTS=-Ob builds them faster,
# but less optimized.
set -e
cd "$(dirname "$0")/.."

for process in ncpeh/api sources portal treatment; do
  image=ncpeh-$(basename "$process"):amd64
  echo "Building $image"
  docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:-}" \
    -f "modules/apps/$process/Dockerfile" -t "$image" .
done

echo "Building ncpeh-identity-provider:amd64"
docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:-}" \
  -f modules/apps/identity-provider/api/Dockerfile -t ncpeh-identity-provider:amd64 \
  https://github.com/the-backend-project/backend.git#main
