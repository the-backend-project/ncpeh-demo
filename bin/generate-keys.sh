#!/bin/sh
# Generates the keys of the demo into compose/, which compose.yaml reads, unless they are there already: the signing key
# of the identity provider, and the key of ncp-se, the contact point of Sweden, with its public JWK set, which the
# client is registered with. They are not committed. Run from the repository root after `mvn package`, as the key of
# ncp-se is made by bin/NcpClient.java with the libraries of the API, before `docker compose up`. To make new keys,
# remove them and the database with `docker compose down`, as ncp-se stays registered with its old key otherwise.
set -e
cd "$(dirname "$0")/.."

if [ ! -f compose/idp-signing-keys.env ]; then
  # Built as in compose.yaml (identity-provider-migrate), but without Compose, which doesn't load compose.yaml while the
  # env files it names are missing
  docker image inspect ncpeh-identity-provider > /dev/null 2>&1 \
    || docker build -t ncpeh-identity-provider -f modules/apps/identity-provider/api/Dockerfile \
         --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:-}" https://github.com/the-backend-project/backend.git#main
  key=$(docker run --rm ncpeh-identity-provider generate-key)
  printf '# The signing keys of the identity provider, made by bin/generate-keys.sh. For local use only.\nSIGNING_KEYS=%s\n' \
    "$key" > compose/idp-signing-keys.env
  echo "Generated compose/idp-signing-keys.env"
fi

if [ ! -f compose/ncp-se.env ] || [ ! -f compose/ncp-se.jwks.json ]; then
  keys=$(java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java generate-key)
  printf '# The private key of ncp-se, made by bin/generate-keys.sh. For local use only.\nNCP_CLIENT_KEY=%s\n' \
    "$(echo "$keys" | sed -n 1p)" > compose/ncp-se.env
  echo "$keys" | sed -n 2p > compose/ncp-se.jwks.json
  echo "Generated compose/ncp-se.env and compose/ncp-se.jwks.json"
fi
