#!/bin/sh
# Records the reachability metadata of HAPI FHIR, which validates the summaries, into the domain module, for the native
# image of the API. Run it after upgrading HAPI FHIR or changing the FHIR packages, with GRAALVM_HOME set to a GraalVM
# 25, and SQL Server and Kafka running as for the tests. Look at the diff before committing the metadata.
#
# It runs NcpehTest on GraalVM with the tracing agent, and keeps what HAPI FHIR and the libraries it loads reach: its
# model classes, its messages, and the FHIR packages and definitions it reads from the class path. The other libraries
# ship their own metadata, and what the tests themselves reach doesn't belong in the image.
set -e
cd "$(dirname "$0")/.."
: "${GRAALVM_HOME:?Set GRAALVM_HOME to a GraalVM 25}"
work=modules/apps/ncpeh/api/target/native-metadata
rm -rf "$work"
mkdir -p "$work/bin"
# Surefire runs the tests with the java it is given, which must be called java
cat > "$work/bin/java" <<EOF
#!/bin/sh
exec "$GRAALVM_HOME/bin/java" -agentlib:native-image-agent=config-output-dir="$PWD/$work/trace" "\$@"
EOF
chmod +x "$work/bin/java"
mvn -B -q install -DskipTests "$@"
mvn -B -q test -pl :ncpeh-api -Dtest=NcpehTest -Djvm="$PWD/$work/bin/java" "$@"
python3 -I - "$work/trace/reachability-metadata.json" \
  modules/apps/ncpeh/domain/src/main/resources/META-INF/native-image/ca.uhn.hapi.fhir/hapi-fhir-validation/reachability-metadata.json <<'EOF'
import json, sys
types = ('org.hl7.fhir.', 'ca.uhn.fhir.', 'com.ctc.wstx.', 'com.github.benmanes.caffeine.', 'com.helger.schematron.',
         'javax.xml.stream.')
resources = ('fhir/packages/', 'ca/uhn/fhir/', 'org/hl7/fhir/', 'com/ibm/icu/', 'META-INF/services/ca.uhn.fhir.',
             'META-INF/services/javax.xml.stream.', 'Messages', 'oidregistry.csv')
bundles = ('Messages', 'ca.uhn.fhir.')
trace = json.load(open(sys.argv[1]))
metadata = {
    'reflection': [e for e in trace.get('reflection', []) if isinstance(e['type'], str) and e['type'].startswith(types)],
    # HAPI FHIR also looks for the packages relative to a class of its own, where they aren't
    'resources': [e for e in trace.get('resources', [])
                  if ('glob' in e and e['glob'].startswith(resources) and not e['glob'].startswith('ca/uhn/fhir/util/'))
                  or ('bundle' in e and e['bundle'].startswith(bundles))],
}
with open(sys.argv[2], 'w') as out:
    json.dump(metadata, out, indent=2)
    out.write('\n')
EOF
