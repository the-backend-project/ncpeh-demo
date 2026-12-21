#!/bin/sh
# Checks that the demo run by `docker compose up` answers: a summary asked for as the contact point of Sweden, with a
# DPoP-bound access token of ncp-se, the disclosure of it in the access log of the citizen portal, the application of
# the country of treatment, signed in to as a doctor with the eID stub, and the page of the access log, signed in to as
# the patient, which shows the doctor's lookup. Run from the repository root once the services are started, after `mvn package`, as
# bin/NcpClient.java runs with the libraries of the API. Needs curl, jq and Java. CI runs it.
set -e
cd "$(dirname "$0")/.."

patient=14835840264

echo "Waiting for the services"
for port in 8080 8081 8082 8083 8084; do
  for _ in $(seq 1 180); do
    curl -sf "localhost:$port/health" > /dev/null && break
    sleep 1
  done
  curl -sf "localhost:$port/health" > /dev/null || { echo "Nothing answers on port $port" >&2; exit 1; }
done
# ncp-se is registered once the identity provider answers
for _ in $(seq 1 60); do
  [ "$(docker compose ps -a --format '{{.State}} {{.ExitCode}}' register-clients)" = "exited 0" ] && break
  sleep 1
done

echo "Asking for the summary of $patient as ncp-se"
key=$(sed -n 's/^NCP_CLIENT_KEY=//p' compose/ncp-se.env)
java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java summary http://localhost:8080 http://localhost:8081 ncp-se "$key" "$patient" \
  > /tmp/ncpeh-summary.txt 2> /dev/null
status=$(head -1 /tmp/ncpeh-summary.txt)
if [ "$status" != 200 ]; then
  cat /tmp/ncpeh-summary.txt >&2
  exit 1
fi
tail -n +2 /tmp/ncpeh-summary.txt | jq -e '.resourceType == "Bundle" and .type == "document"' > /dev/null
tail -n +2 /tmp/ncpeh-summary.txt \
  | jq -r '.entry[0].resource.section[] | "  \(.title): \(.entry | length) entries\(if .emptyReason then " (\(.emptyReason.coding[0].code))" else "" end)"'

echo "Looking the disclosure up in the access log of the citizen portal"
token=$(curl -sf -u citizen-portal:A_local_citizen_portal_secret -d grant_type=client_credentials -d scope=access-log \
  localhost:8080/token | jq -r .access_token)
for _ in $(seq 1 60); do
  disclosures=$(curl -s -H "Authorization: Bearer $token" "localhost:8084/patients/$patient/disclosures" \
    | jq '.disclosures | length' 2> /dev/null || true)
  [ "${disclosures:-0}" -gt 0 ] && break
  sleep 1
done
[ "${disclosures:-0}" -gt 0 ] || { echo "The access log has no disclosure" >&2; exit 1; }
echo "  $disclosures disclosures"

# Signs in to the app at $1 as $2, as a browser would, following each redirect by hand: the app, the identity provider,
# the page of the eID stub where the person is chosen by name, and back through the identity provider to the app
cookies=$(mktemp)
get() { curl -s -b "$cookies" -c "$cookies" "$@"; }
redirect() { get -o /dev/null -w '%{redirect_url}' "$1"; }
sign_in() {
  page=$(get "$(redirect "$(redirect "$1/signin")")")
  choose=$(echo "$page" | grep -o "href=\"[^\"]*\">$2<" | sed 's/^href="//; s/">.*$//; s/&amp;/\&/g')
  [ -n "$choose" ] || { echo "The eID stub doesn't offer $2" >&2; exit 1; }
  redirect "$(redirect "$(redirect "http://localhost:8082/eid/$choose")")" > /dev/null
}

echo "Signing in to the application of the country of treatment as Dr. Astrid Lindqvist"
sign_in http://localhost:8083 'Dr. Astrid Lindqvist'
get localhost:8083/ | grep -q 'Astrid Lindqvist' || { echo "The doctor isn't signed in" >&2; exit 1; }
echo "Looking the summary of $patient up in the application"
get "localhost:8083/summary?identifier=$patient" | grep -q 'Problem List' \
  || { echo "The application doesn't show the summary" >&2; exit 1; }

echo "Signing in to the page of the access log of the citizen portal as Ingrid Haugen, $patient"
sign_in http://localhost:8084 'Ingrid Haugen'
get localhost:8084/log | grep -q "National identity number $patient" || { echo "The patient isn't signed in" >&2; exit 1; }
echo "Looking for the doctor's lookup in her access log"
for _ in $(seq 1 60); do
  get localhost:8084/log | grep -q 'Dr. Astrid Lindqvist' && break
  sleep 1
done
get localhost:8084/log | grep -q 'Dr. Astrid Lindqvist' \
  || { echo "The page of the access log doesn't show the doctor's lookup" >&2; exit 1; }
rm -f "$cookies"

echo "OK"
