#!/bin/sh
# Configures a stack of the deployment to Azure (modules/tools/deploy), creating it if it doesn't exist: the region, and
# the keys and secrets of the demo, which bin/generate-keys.sh makes for compose.yaml. A setting the stack has already
# is kept, so running it again only adds what is missing. Run from the repository root after `mvn package` and
# bin/build-azure-images.sh, as it makes the signing keys of the identity provider with its image, the key of ncp-se
# with bin/NcpClient.java and the libraries of the API, and the hashes of the clients' secrets with the deployment's
# jar. See "Deploying to Azure" in the README.
#
#   bin/configure-azure.sh <stack> [region]
#
# The region defaults to swedencentral, where the deployment of deploy-azure has been tested.
set -e
cd "$(dirname "$0")/.."
[ -n "$1" ] || { echo "Usage: bin/configure-azure.sh <stack> [region]" >&2; exit 2; }
stack=$1
region=${2:-swedencentral}

pulumi() {
  command pulumi --cwd modules/tools/deploy --stack "$stack" "$@"
}

# Whether the stack has the setting
has() {
  pulumi config get "$1" > /dev/null 2>&1
}

# Sets the secret on standard input, which keeps it out of the arguments of the process
secret() {
  pulumi config set --secret "$1" > /dev/null
  echo "Set $1"
}

command pulumi --cwd modules/tools/deploy stack select --create "$stack"

has azure-native:location || pulumi config set azure-native:location "$region"

if ! has signingKeys; then
  docker run --rm --platform linux/amd64 "${IDENTITY_PROVIDER_IMAGE:-ncpeh-identity-provider:amd64}" generate-key \
    | tr -d '\n' | secret signingKeys
fi
for name in bootstrapClientSecret eidClientSecret; do
  has "$name" || openssl rand -hex 32 | tr -d '\n' | secret "$name"
done

# The clients the identity provider imports, with the BCrypt hashes of their secrets
for client in treatment citizenPortal; do
  if ! has "${client}ClientSecretHash"; then
    value=$(openssl rand -hex 32)
    printf '%s' "$value" | secret "${client}ClientSecret"
    pulumi config set --plaintext "${client}ClientSecretHash" "$(echo "$value" | java -jar modules/tools/deploy/target/ncpeh-deploy.jar hash-secret)"
  fi
done

if ! has ncpClientKey; then
  keys=$(java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java generate-key)
  echo "$keys" | sed -n 1p | tr -d '\n' | secret ncpClientKey
  pulumi config set --plaintext ncpJwks "$(echo "$keys" | sed -n 2p)"
fi

echo "Stack $stack is configured. Deploy it with: pulumi --cwd modules/tools/deploy --stack $stack up"
