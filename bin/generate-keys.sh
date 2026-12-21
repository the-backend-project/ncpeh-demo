#!/bin/sh
# Generates the keys of the demo into compose/, which compose.yaml reads, unless they are there already: the signing key
# of the identity provider, the signing key of the eID stub, and the key of ncp-se, the contact point of Sweden, with its
# public JWK set, which the client is registered with. They are not committed. Run from the repository root after
# `mvn package`, as the eID stub's key is made by its jar, and the key of ncp-se by bin/NcpClient.java with the
# libraries of the API, before `docker compose up`. To make new keys,
# remove them and the database with `docker compose down`, as ncp-se stays registered with its old key otherwise.
set -e
cd "$(dirname "$0")/.."

if [ ! -f compose/idp-signing-keys.env ]; then
  # The image of compose.yaml, read from its line rather than with Compose, which doesn't load compose.yaml while the
  # env files it names are missing
  image=$(sed -n 's/^x-identity-provider-image: &identity-provider-image //p' compose.yaml)
  key=$(docker run --rm --platform linux/amd64 "$image" generate-key)
  printf '# The signing keys of the identity provider, made by bin/generate-keys.sh. For local use only.\nSIGNING_KEYS=%s\n' \
    "$key" > compose/idp-signing-keys.env
  echo "Generated compose/idp-signing-keys.env"
fi

if [ ! -f compose/eid-signing-key.env ]; then
  key=$(java -jar modules/apps/sources/target/ncpeh-sources.jar generate-key)
  printf '# The signing key of the eID stub, made by bin/generate-keys.sh. For local use only.\nEID_SIGNING_KEY=%s\n' \
    "$key" > compose/eid-signing-key.env
  echo "Generated compose/eid-signing-key.env"
fi

if [ ! -f compose/ncp-se.env ] || [ ! -f compose/ncp-se.jwks.json ]; then
  keys=$(java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java generate-key)
  printf '# The private key of ncp-se, made by bin/generate-keys.sh. For local use only.\nNCP_CLIENT_KEY=%s\n' \
    "$(echo "$keys" | sed -n 1p)" > compose/ncp-se.env
  echo "$keys" | sed -n 2p > compose/ncp-se.jwks.json
  echo "Generated compose/ncp-se.env and compose/ncp-se.jwks.json"
fi
