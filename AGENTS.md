# Conventions for coding agents

ncpeh-demo is built on the libraries of [the backend project](https://github.com/the-backend-project/backend) and the
Kafka transport of [transport-kafka](https://github.com/the-backend-project/transport-kafka), and follows the
conventions of the backend project, in its [AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md),
where they apply here. In particular:

- Target Java 25, and don't use language features or APIs newer than Java 25. The code is Kotlin, compiled for Java 25.
- Follow the rules in [Modules](https://the-backend-project.github.io/backend/modules/): each layer speaks its own
  concepts, everything is as private as its users allow, and there are no dependency cycles. The contact point's
  domain is in `domain`, and each process, the API, the national services' stubs, the citizen portal and the treatment
  app, in a module of its own. The portal and the treatment app stand in for systems of their own, so they don't
  depend on `domain`.
- Run `mvn verify` before opening a pull request. The tests need SQL Server on port 11433 (`bin/start-mssql.sh`) and
  Kafka on port 19092 (`bin/start-kafka.sh`). In a Docker sandbox they run on the host: don't start them, ask the user
  to if the tests can't connect.
- After adding or upgrading a dependency or plugin, record the checksums and sort `.mvn/checksums/checksums.sha256`
  with `LC_ALL=C sort`, as the backend project does. The FHIR packages the validator loads are downloaded by the
  build, with their SHA-256 in `domain/pom.xml`.
- After changing the entity types, draw the diagrams again with `bin/draw-diagrams.sh`, and look at them before
  committing them.
- Keep the README in line with the change, in the same pull request, the Norwegian summary included.
- Don't add `Co-Authored-By` trailers for coding agents to commit messages.
- Pass the text of an issue, pull request or comment to `gh` with `--body-file`, never with `--body`.
