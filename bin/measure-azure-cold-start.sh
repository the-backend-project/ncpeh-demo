#!/bin/sh
# Measures the first summary after a cold start of the demo deployed to Azure (modules/tools/deploy): asked for as the
# contact point of Sweden, as bin/check-azure.sh asks, once the apps have had no requests for a while, and then a
# second one, warm. It prints how long the token and each summary took, what the database's status was, and from
# Application Insights and Azure Monitor where the time went: when each app's Functions host started, the requests the
# apps answered and how long they took, how long each process took to listen and the API to warm the validator up,
# and the memory of the API's instance, with its Functions host, against apiInstanceMemory.
#
#   bin/measure-azure-cold-start.sh <stack> [<idle minutes>]
#
# With idle minutes, it waits that long first, in which nothing else must call the apps, nor the treatment app or the
# portal be open in a browser. The apps scale to zero after some minutes without requests, and the free database pauses
# after 60 minutes without connections: 10 minutes measures a cold start of the apps with the database up, and 70 one
# with the database paused. Run from the repository root after `mvn package`, as bin/NcpClient.java runs with the
# libraries of the API, with Pulumi logged in to the backend of the stack and the Azure CLI to its subscription, with
# the CLI's extension application-insights (`az extension add --name application-insights`). Needs curl, jq and Java.
set -e
cd "$(dirname "$0")/.."
[ -n "$1" ] || { echo "Usage: bin/measure-azure-cold-start.sh <stack> [<idle minutes>]" >&2; exit 2; }
stack=$1
idle=${2:-0}
patient=14835840264

pulumi() {
  command pulumi --cwd modules/tools/deploy --stack "$stack" "$@"
}

idp=$(pulumi stack output identityProviderUrl)
api=$(pulumi stack output apiUrl)
sources=$(pulumi stack output sourcesUrl)
database=$(pulumi stack output databaseId)
key=$(pulumi config get ncpClientKey)
memory=$(pulumi config get apiInstanceMemory 2> /dev/null || echo 4096)
# The URLs end with a slash, which the issuer, the audience of the client's assertion, doesn't
idp=${idp%/} api=${api%/} sources=${sources%/}

# The function app of the URL, each in a resource group of its own, and its Application Insights
app() {
  host=$(echo "$1" | sed 's|^https://||; s|/.*$||')
  az functionapp list --query "[?defaultHostName=='$host'].id | [0]" -o tsv
}
insights() {
  az resource list --resource-group "$(echo "$1" | cut -d/ -f5)" --resource-type microsoft.insights/components \
    --query '[0].id' -o tsv
}
idp_app=$(app "$idp") api_app=$(app "$api") sources_app=$(app "$sources")
for id in "$idp_app" "$api_app" "$sources_app"; do
  [ -n "$id" ] || { echo "Found no function app of the stack's URLs in the subscription" >&2; exit 1; }
done

if [ "$idle" -gt 0 ]; then
  echo "Waiting $idle minutes without requests, until $(date -d "+$idle minutes" +%H:%M 2> /dev/null || date -v "+${idle}M" +%H:%M)"
  sleep $((idle * 60))
fi

echo "Database: $(az sql db show --ids "$database" --query status -o tsv)"
start=$(date -u +%Y-%m-%dT%H:%M:%SZ)
answer=$(mktemp)
summary() {
  t0=$(date +%s)
  java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java summary "$idp" "$api" ncp-se "$key" "$patient" \
    2>&1 > "$answer" | grep -E '^(Token|Summary):' | sed 's/^/  /'
  echo "  In all $(($(date +%s) - t0)) s, with starting the JVM of the client and compiling it"
  # The status and the body of the answer of the API, or of the identity provider if it refused the token
  [ "$(head -1 "$answer")" = 200 ] || tail -n +2 "$answer" | cut -c 1-500 | sed 's/^/  /'
}
echo "The first summary, at $start"
summary
echo "A second summary"
summary
rm -f "$answer"

# Application Insights takes a few minutes to show what it has received
echo "Waiting 5 minutes for Application Insights and Azure Monitor"
sleep 300

query() {
  az monitor app-insights query --ids "$(insights "$1")" --analytics-query "$2" --query 'tables[0].rows' -o tsv
}
for app in "$idp_app" "$sources_app" "$api_app"; do
  echo "$(basename "$app"), from $start"
  query "$app" "
    union
      (traces | where message startswith 'Initializing Host' or message startswith 'Host started'
         or message startswith 'Listening on port' or message has 'the validator' | project timestamp, what = message),
      (requests | project timestamp, what = strcat(name, ' ', resultCode, ' in ', round(duration), ' ms'))
    | where timestamp >= datetime($start)
    | order by timestamp asc
    | project format_datetime(timestamp, 'HH:mm:ss.fff'), what" | sed 's/^/  /'
done

# Up to now, as the API's instance stays a while after the summaries, and Azure Monitor shows a minute late
end=$(date -u +%Y-%m-%dT%H:%M:%SZ)
echo "Memory of the API's instances, at most in each minute, of $memory MB"
# The backticks are a literal of JMESPath
# shellcheck disable=SC2016
az monitor metrics list --resource "$api_app" --metric MemoryWorkingSet --aggregation Maximum --interval PT1M \
  --start-time "$start" --end-time "$end" --query 'value[0].timeseries[0].data[?maximum > `0`].[timeStamp, maximum]' \
  -o tsv > /tmp/ncpeh-memory.txt \
  || true
if [ -s /tmp/ncpeh-memory.txt ]; then
  awk '{ printf "  %s %d MB\n", substr($1, 12, 5), $2 / 1048576 }' /tmp/ncpeh-memory.txt
else
  echo "  None: the API had no instance, or its metrics are named otherwise:"
  az monitor metrics list-definitions --resource "$api_app" --query '[].name.value' -o tsv | sed 's/^/    /'
fi
rm -f /tmp/ncpeh-memory.txt
