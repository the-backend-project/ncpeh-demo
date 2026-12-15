#!/bin/sh
# Registers ncp-se, the contact point of Sweden, at the identity provider with its public keys, as a client of
# private_key_jwt with the claim country, whose access tokens are bound by DPoP. Imported clients authenticate with
# secrets only, so it is registered with the bootstrap client instead. Run by compose.yaml once the identity provider
# answers; a client id taken by an earlier run is left as it is.
set -e
until response=$(curl -sf -u "$BOOTSTRAP_CLIENT_ID:$BOOTSTRAP_CLIENT_SECRET" -d grant_type=client_credentials "$ISSUER/token"); do
  sleep 1
done
token=$(echo "$response" | sed 's/.*"access_token" *: *"\([^"]*\)".*/\1/')
status=$(curl -s -o /tmp/response -w '%{http_code}' \
  -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  --data-binary @- "$ISSUER/clients" <<JSON
{
  "client_id": "ncp-se",
  "scope": "patient-summary",
  "token_endpoint_auth_method": "private_key_jwt",
  "jwks": $(cat /ncp-se.jwks.json),
  "claims": {"country": "SE"},
  "dpop_bound_access_tokens": true
}
JSON
)
cat /tmp/response; echo
case "$status" in
  2??) echo "Registered ncp-se" ;;
  *) grep -q 'taken' /tmp/response && echo "ncp-se was registered already" || exit 1 ;;
esac
