#!/bin/sh
# Registers ncp-se, the contact point of Sweden, at the identity provider with its public keys, as a client of
# private_key_jwt with the claim country, whose access tokens are bound by DPoP. Imported clients authenticate with
# secrets only, so it is registered with the bootstrap client instead. Run by compose.yaml once the identity provider
# answers, with the keys in /ncp-se.jwks.json, and by the deployment to Azure (modules/tools/deploy), with the keys in
# NCP_JWKS and ATTEMPTS set, as the identity provider may take a while to start. A client id taken by an earlier run is
# left as it is.
set -e
attempts=0
until response=$(curl -sf -u "$BOOTSTRAP_CLIENT_ID:$BOOTSTRAP_CLIENT_SECRET" -d grant_type=client_credentials "$ISSUER/token"); do
  attempts=$((attempts + 1))
  if [ -n "$ATTEMPTS" ] && [ "$attempts" -ge "$ATTEMPTS" ]; then
    echo "The identity provider at $ISSUER gave the bootstrap client no token after $attempts attempts" >&2
    exit 1
  fi
  sleep 1
done
token=$(echo "$response" | sed 's/.*"access_token" *: *"\([^"]*\)".*/\1/')
jwks=${NCP_JWKS:-$(cat /ncp-se.jwks.json)}
body=$(mktemp)
status=$(curl -s -o "$body" -w '%{http_code}' \
  -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  --data-binary @- "$ISSUER/clients" <<JSON
{
  "client_id": "ncp-se",
  "scope": "patient-summary",
  "token_endpoint_auth_method": "private_key_jwt",
  "jwks": $jwks,
  "claims": {"country": "SE"},
  "dpop_bound_access_tokens": true
}
JSON
)
cat "$body"; echo
case "$status" in
  2??) echo "Registered ncp-se" ;;
  *) grep -q 'taken' "$body" && echo "ncp-se was registered already" || exit 1 ;;
esac
