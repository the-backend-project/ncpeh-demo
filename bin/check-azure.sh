#!/bin/sh
# Checks that the demo deployed to Azure (modules/tools/deploy) answers, as bin/check-compose.sh checks it in Compose: a
# summary asked for as the contact point of Sweden, with a DPoP-bound access token of ncp-se, and the disclosure of it
# in the access log of the citizen portal, looked up, and shown in its page to the patient, signed in with the eID stub
# as Ingrid Haugen. Run from the repository root after
# `mvn package`, as bin/NcpClient.java runs with the libraries of the API, with Pulumi logged in to the backend of the
# stack. Needs curl, jq and Java. The workflow deploy.yml runs it after deploying a release.
#
#   bin/check-azure.sh <stack>
#
# The apps scale to zero and their databases pause, so the first requests start them, which may take minutes: the API
# loads the validator, and a paused database resumes. Each step is tried again for up to 10 minutes.
set -e
cd "$(dirname "$0")/.."
[ -n "$1" ] || { echo "Usage: bin/check-azure.sh <stack>" >&2; exit 2; }
stack=$1
patient=14835840264
deadline=600

pulumi() {
  command pulumi --cwd modules/tools/deploy --stack "$stack" "$@"
}

# Runs the command until it succeeds, for up to $deadline seconds
retry() {
  start=$(date +%s)
  until "$@"; do
    if [ $(($(date +%s) - start)) -ge "$deadline" ]; then
      echo "Gave up after $deadline seconds" >&2
      return 1
    fi
    sleep 10
  done
}

idp=$(pulumi stack output identityProviderUrl)
api=$(pulumi stack output apiUrl)
sources=$(pulumi stack output sourcesUrl)
portal=$(pulumi stack output portalUrl)
# The URLs end with a slash
idp=${idp%/} api=${api%/} sources=${sources%/} portal=${portal%/}

echo "Waiting for the apps"
for url in "$idp" "$api" "$portal"; do
  retry curl -sf --max-time 120 "$url/health" -o /dev/null
done

echo "Asking for the summary of $patient as ncp-se"
summary=$(mktemp)
ask() {
  java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java summary "$idp" "$api" ncp-se \
    "$(pulumi config get ncpClientKey)" "$patient" > "$summary" 2> /dev/null || true
  status=$(head -1 "$summary")
  [ "$status" = 200 ] || { echo "  $status, trying again" >&2; return 1; }
}
retry ask || { cat "$summary" >&2; exit 1; }
tail -n +2 "$summary" | jq -e '.resourceType == "Bundle" and .type == "document"' > /dev/null
tail -n +2 "$summary" \
  | jq -r '.entry[0].resource.section[] | "  \(.title): \(.entry | length) entries\(if .emptyReason then " (\(.emptyReason.coding[0].code))" else "" end)"'
rm -f "$summary"

echo "Looking the disclosure up in the access log of the citizen portal"
token=$(curl -sf -u "citizen-portal:$(pulumi config get citizenPortalClientSecret)" -d grant_type=client_credentials \
  -d scope=access-log "$idp/token" | jq -r .access_token)
# The API delivers the disclosure to the portal after answering, over HTTP, or with disclosures set to kafka through
# Event Hubs, which the Functions host of the portal consumes it from with its Kafka trigger
logged() {
  disclosures=$(curl -s --max-time 120 -H "Authorization: Bearer $token" "$portal/patients/$patient/disclosures" \
    | jq '.disclosures | length' 2> /dev/null || true)
  [ "${disclosures:-0}" -gt 0 ]
}
retry logged || { echo "The access log has no disclosure" >&2; exit 1; }
echo "  $disclosures disclosures"

echo "Signing in to the page of the access log as Ingrid Haugen, $patient"
# As a browser would, following each redirect by hand: the portal, the identity provider, the page of the eID stub
# where the patient is chosen, and back through the identity provider to the portal
cookies=$(mktemp)
get() { curl -s --max-time 120 -b "$cookies" -c "$cookies" "$@"; }
redirect() { get -o /dev/null -w '%{redirect_url}' "$1"; }
page=$(get "$(redirect "$(redirect "$portal/signin")")")
choose=$(echo "$page" | grep -o 'href="[^"]*">Ingrid Haugen<' | sed 's/^href="//; s/">.*$//; s/&amp;/\&/g')
[ -n "$choose" ] || { echo "The eID stub doesn't offer Ingrid Haugen" >&2; exit 1; }
redirect "$(redirect "$(redirect "$sources/eid/$choose")")" > /dev/null
echo "Fetching the page of her access log"
get "$portal/log" | grep -q 'ncp-se</td>' \
  || { echo "The page of the access log doesn't show the disclosure" >&2; exit 1; }
rm -f "$cookies"

echo "OK"
