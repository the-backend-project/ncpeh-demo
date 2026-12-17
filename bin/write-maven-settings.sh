#!/bin/sh
# Writes ~/.m2/settings.xml with the credentials of the three repositories of GitHub Packages in pom.xml, the backend
# libraries, the Kafka transport and deploy-azure, from GITHUB_ACTOR and GITHUB_TOKEN, which Maven reads when it runs.
# CI runs it; locally, put your own token in your settings.xml instead (see the README).
set -e
mkdir -p ~/.m2
cat > ~/.m2/settings.xml <<'XML'
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>${env.GITHUB_ACTOR}</username>
      <password>${env.GITHUB_TOKEN}</password>
    </server>
    <server>
      <id>github-transport-kafka</id>
      <username>${env.GITHUB_ACTOR}</username>
      <password>${env.GITHUB_TOKEN}</password>
    </server>
    <server>
      <id>github-deploy-azure</id>
      <username>${env.GITHUB_ACTOR}</username>
      <password>${env.GITHUB_TOKEN}</password>
    </server>
  </servers>
</settings>
XML
