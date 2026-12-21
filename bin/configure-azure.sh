#!/bin/sh
# Configures a stack of the deployment to Azure (modules/tools/deploy), creating it if it doesn't exist: the region, and
# the keys and secrets of the demo, which bin/generate-keys.sh makes for compose.yaml. A setting the stack has already
# is kept, so running it again only adds what is missing. Run from the repository root after `mvn package`, as it makes
# the signing keys of the identity provider with its image, the stack's identityProviderImage or else the one of
# compose.yaml, the signing key of the eID stub with its jar, the keys of ncp-se and of the API's client ncpeh-api with
# bin/NcpClient.java and the libraries of the API, and the hashes of the clients' secrets with the deployment's jar. See
# "Deploying to Azure" in README.en.md.
#
#   bin/configure-azure.sh <stack> [region]
#
# The region defaults to swedencentral, where the deployment of deploy-azure has been tested.
# A new stack's secrets are encrypted by the secrets provider in PULUMI_SECRETS_PROVIDER, if set, such as the key in
# Key Vault that bin/bootstrap-github.sh of deploy-azure makes for the workflow
# deploy.yml, and otherwise by Pulumi's default. See "Deploying a release" in README.en.md.
# The deployment needs curl besides, which calls the function apps provisioning the database and running the migrate
# admin processes, so this checks that it is there.
set -e
cd "$(dirname "$0")/.."
[ -n "$1" ] || { echo "Usage: bin/configure-azure.sh <stack> [region]" >&2; exit 2; }
stack=$1
region=${2:-swedencentral}
command -v curl > /dev/null || { echo "The deployment needs curl, which calls the provisioning and migrate function apps" >&2; exit 1; }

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

command pulumi --cwd modules/tools/deploy stack select --create \
  ${PULUMI_SECRETS_PROVIDER:+--secrets-provider "$PULUMI_SECRETS_PROVIDER"} "$stack"

has azure-native:location || pulumi config set azure-native:location "$region"

if ! has signingKeys; then
  image=$(pulumi config get identityProviderImage 2> /dev/null \
    || sed -n 's/^x-identity-provider-image: &identity-provider-image //p' compose.yaml)
  docker run --rm --platform linux/amd64 "$image" generate-key \
    | tr -d '\n' | secret signingKeys
fi
for name in bootstrapClientSecret eidClientSecret; do
  has "$name" || openssl rand -hex 32 | tr -d '\n' | secret "$name"
done
# The key the eID stub signs its ID tokens with, the same on all its instances
has eidSigningKey || java -jar modules/apps/sources/target/ncpeh-sources.jar generate-key | tr -d '\n' | secret eidSigningKey

# The clients the identity provider imports, with the BCrypt hashes of their secrets
for client in treatment citizenPortal; do
  if ! has "${client}ClientSecretHash"; then
    value=$(openssl rand -hex 32)
    printf '%s' "$value" | secret "${client}ClientSecret"
    pulumi config set --plaintext "${client}ClientSecretHash" "$(echo "$value" | java -jar modules/tools/deploy/target/ncpeh-deploy.jar hash-secret)"
  fi
done

# The clients of private_key_jwt, which the deployment registers with their public keys: ncp-se, and ncpeh-api, which
# the API delivers the disclosures to the portal as
for client in ncp api; do
  if ! has "${client}ClientKey"; then
    keys=$(java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java generate-key)
    echo "$keys" | sed -n 1p | tr -d '\n' | secret "${client}ClientKey"
    pulumi config set --plaintext "${client}Jwks" "$(echo "$keys" | sed -n 2p)"
  fi
done

echo "Stack $stack is configured. Deploy it with: pulumi --cwd modules/tools/deploy --stack $stack up"
