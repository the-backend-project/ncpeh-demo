#!/bin/sh
# Builds the images the deployment to Azure (modules/tools/deploy) deploys, for linux/amd64, which Azure Functions runs:
# the four processes, from the jars that Maven built. They are tagged amd64, e.g. ncpeh-api:amd64, so that they don't
# replace the images compose.yaml builds for the local platform. Given a stack, it sets them in the stack's
# configuration, apiImage, sourcesImage, portalImage and treatmentImage, in place of the images of the release the
# stack deploys otherwise. The identity provider isn't built: the deployment pulls the image the backend project
# publishes. Run from the repository root after `mvn package -DskipTests`. See "Deploying" in README.en.md.
#
#   bin/build-azure-images.sh [<stack>]
#
# On an arm64 machine, such as a Mac with Apple Silicon, the native images are built under emulation, which takes
# long, the API's in particular. Building on an amd64 machine avoids that. NATIVE_IMAGE_OPTS=-Ob builds them faster,
# but less optimized.
set -e
cd "$(dirname "$0")/.."
stack=$1

# Each module with the setting of its image
processes="ncpeh/api:apiImage sources:sourcesImage portal:portalImage treatment:treatmentImage"

for process in $processes; do
  module=${process%%:*}
  image=ncpeh-$(basename "$module"):amd64
  echo "Building $image"
  docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:-}" \
    -f "modules/apps/$module/Dockerfile" -t "$image" .
done

# Set once all are built, so that a build that fails leaves the stack as it was
if [ -n "$stack" ]; then
  for process in $processes; do
    module=${process%%:*}
    pulumi --cwd modules/tools/deploy --stack "$stack" config set "${process#*:}" "ncpeh-$(basename "$module"):amd64"
  done
fi
