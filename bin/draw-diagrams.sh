#!/bin/sh
# Draws the diagrams of the README into docs/images: from the entity types of the API, the sequence diagram of a summary
# request from docs/summary-request.puml, and the deployment to Azure from the Pulumi program in modules/tools/deploy.
# Run it after changing any of them, and commit the diagrams.
#
# The deployment diagram is drawn with the configuration of the stack selected in modules/tools/deploy, or of the stack
# in DEPLOY_STACK, which it reads with `pulumi config --show-secrets`: it needs Pulumi and the stack's secrets provider,
# such as PULUMI_CONFIG_PASSPHRASE. It creates nothing in Azure. See "Deploying to Azure" in README.en.md.
set -e
cd "$(dirname "$0")/.."
mvn -B -q package -am -pl :ncpeh-diagrams,:ncpeh-deploy -DskipTests "$@"
java -jar modules/tools/diagrams/target/ncpeh-diagrams.jar
cd modules/tools/deploy
java -jar target/ncpeh-deploy.jar diagram ../../../docs/images/deployment.svg ${DEPLOY_STACK:+"$DEPLOY_STACK"}
echo docs/images/deployment.svg
