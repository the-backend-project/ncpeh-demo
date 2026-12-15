#!/bin/sh
# Draws the diagrams of the README into docs/images, from the entity types of the API. Run it after changing them, and
# commit the diagrams.
set -e
cd "$(dirname "$0")/.."
mvn -B -q package -am -pl :ncpeh-diagrams -DskipTests "$@"
java -jar modules/tools/diagrams/target/ncpeh-diagrams.jar
