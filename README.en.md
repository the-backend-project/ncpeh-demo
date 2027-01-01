# ncpeh-demo

[Les på norsk](README.md)

<sub>Powered by [The Backend Project](https://the-backend-project.github.io/backend/)</sub>

**What it is:** a demo of a National Contact Point for eHealth (NCPeH) for Norway, as the country of affiliation, as the
[European Health Data
Space](https://health.ec.europa.eu/ehealth-digital-health-and-care/european-health-data-space-regulation-ehds_en) is to
make it. Under the EHDS Regulation, [Regulation (EU) 2025/327](https://eur-lex.europa.eu/eli/reg/2025/327/oj/eng), the
contact points exchange the Patient Summaries of their patients through
[MyHealth@EU](https://health.ec.europa.eu/ehealth-digital-health-and-care/electronic-cross-border-health-services_en)
from 26 March 2029, in the European electronic health record exchange format (Article 15), and each patient has the
right to see who has accessed their data (Article 9). The demo shares the Patient Summaries of Norwegian patients with
health professionals in other countries as [FHIR R4](https://hl7.org/fhir/R4/) documents of HL7 Europe's [European
Patient Summary](https://build.fhir.org/ig/hl7-eu/eps/) profiles, made for that format, and shows each patient who has
seen theirs.

> **Not what runs today.** MyHealth@EU as it runs today, under the cross-border healthcare directive, [Directive
> 2011/24/EU](https://eur-lex.europa.eu/eli/dir/2011/24/oj/eng), exchanges CDA documents over IHE XCPD and XCA, with
> SAML assertions and the certificates of the eHDSI PKI (see [MyHealth@EU today](#myhealtheu-today)). Nor is the demo
> Norway's contact point, or connected to MyHealth@EU: the national services and the eID are stubs with made-up patients
> (see [Gaps](#gaps)).

## Try it

> [!WARNING]
> The system goes to sleep after a period of inactivity, and then takes about a minute to answer. Meanwhile, the
> treatment app and the citizen portal show a page saying that the system is starting up again, with an estimate of
> how long it takes, which reloads itself until the system answers.

You are a doctor in Sweden. Open the treatment app at <https://ncpeh-treatment-i9h195fc.azurewebsites.net>, or at
<http://localhost:8083> in [Compose](#running):

1. **Sign in**, and choose one of the fictional doctors of the Swedish eID stub. There is no password.
2. Look up **14835840264**, Ingrid Haugen, for her whole summary.
3. See the patient's side: open the citizen portal's access log, at
   <https://ncpeh-portal-rxxgneqz.azurewebsites.net/log>, or <http://localhost:8084/log>, and sign in at the eID stub
   as Ingrid Haugen. Her log shows who looked, from where and why.
4. Look up the other patients, and see what the doctor gets:
   - **02918511353**, Lars Berg: a summary with no known allergies.
   - **23867225269**: a refusal, as the patient has opted out of sharing their summary across borders.
   - **09814933366**: a partial summary, as the medication list fails.
   - **30889114491**: a partial summary, as the core health record is too slow.
   - **05856627766**: an invalid summary, which isn't disclosed, as the core health record has a problem without a code.

## What the demo shows

- **Every lookup leaves an audit trail.** The contact point remembers who asked for which patient's summary, from which
  country and for what purpose, which national services answered, and what was disclosed, or why not. Personal data is
  masked where the trail doesn't need it, and refusals, failures and national services that don't answer are warnings
  for the operators.
- **The doctor gets an answer even when a service fails.** The national services, here stubs of the Population
  Register (Folkeregisteret), the Summary Care Record (Kjernejournal) and the Patient's Medication List (Pasientens
  legemiddelliste), are asked with a short timeout. A service that fails or is slow doesn't fail the lookup: the
  doctor gets what there is, and the summary says what information is missing.
- **Only the holder of the key may ask.** The contact point of another country authenticates with a client assertion
  signed with its own key, and gets an access token bound to that key with DPoP, as [HelseID][helseid] requires of its
  clients. A token that leaks can't be used without the key, and the country asking is the one the token says, not the
  one the request claims. Doctors and patients sign in with the eID (see [Security](#security)).
- **The patient sees who looked**, as Article 9 of the EHDS Regulation entitles them to. Every disclosure goes into an
  access log in a citizen portal, where the patient signs in with the eID and sees who looked at the summary, from where
  and why.

The rest of this README is for developers: how the demo is built, run and deployed.

## How it is built

The demo is written in Kotlin, for Java 25, on the libraries of [The Backend
Project](https://the-backend-project.github.io/backend/), with the
[HTTP inbox](https://the-backend-project.github.io/backend/http-inbox/), the
[HTTP outbox](https://the-backend-project.github.io/backend/http-outbox/) and the Kafka transport of
[transport-kafka](https://github.com/the-backend-project/transport-kafka):

- The API is a FHIR R4 API: the operation `$summary` answers with a `Bundle` of type `document`, or an
  `OperationOutcome`, and `GET /metadata` with a `CapabilityStatement` (see [Endpoints](#endpoints)). The summary is
  built and validated with [HAPI FHIR](https://hapifhir.io), a Java library.
- The audit trail is the event log. Each lookup is an entity, whose events say what happened, and refusals, failures
  and unavailable national services are Warning events, for the operators' dashboards.
- The national services are asked by at-most-once outbox requests.
- Disclosures are published to Kafka by the Kafka outbox, and the citizen portal consumes them with the Kafka inbox. On
  Azure, the API delivers them to the portal over HTTP instead, with the HTTP outbox, which spares the deployment a
  Kafka broker (see [Disclosures](#disclosures)).

## Modules

ncpeh-demo is laid out as the [backend project](https://the-backend-project.github.io/backend/modules/) is: the
modules are in `modules/`, the contact point and the systems it talks to in `modules/apps`, and what the build runs
besides them in `modules/tools`. The contact point is made of a module for its domain and a module for its process, as
the [apps of the backend project](https://the-backend-project.github.io/backend/apps/#modules-of-an-app) are. Each
process is an image of its own, a native image built by the `Dockerfile` in its module.

```
modules/apps/
  ncpeh/        the contact point
    domain/     ncpeh-domain: the summary requests, the national services, the assembly, transcoding and validation
                of the summaries, a library without a main class
    api/        ncpeh-api: the FHIR API of the contact point, and the migration of its schema
    database/   the SQL that sets up the local database, which compose.yaml runs
  sources/      ncpeh-sources: stubs of the national services, the Population Register, the Summary Care Record and
                the Patient's Medication List, and of the eID which professionals and patients sign in with
  portal/       ncpeh-portal: the access logs of a citizen portal, kept from the disclosures of the API, which patients
                sign in to
  treatment/    ncpeh-treatment: the web app of a health professional abroad, which looks up summaries through the API
modules/tools/
  diagrams/     ncpeh-diagrams: draws the diagrams of the entity types below, and the sequence diagram of a
                summary request from docs/summary-request.puml, into docs/images, run by bin/draw-diagrams.sh
  deploy/       ncpeh-deploy: the Pulumi program deploying the demo to Azure Functions, see Deploying to Azure, which
                also draws its deployment diagram
```

The portal and the treatment app stand in for systems of their own: they don't depend on the domain, only on what the
contact point publishes and answers.

## A summary request

A doctor in Sweden signs in to the treatment app, and looks up the summary of a Norwegian patient, across the systems
of the demo:

![A doctor signing in and asking for a patient summary](docs/images/summary-request.svg)

1. **Sign-in.** The treatment app signs the doctor in at the identity provider, by the authorization code flow with
   PKCE, and the identity provider signs them in with the eID stub. The treatment app redeems the code for an ID token,
   and keeps a session cookie.
2. **Token.** The treatment app gets an access token as the contact point of Sweden, the client `ncp-se`, with a client
   assertion and DPoP. It gets it in the background, ahead of the lookups, and the next one before it expires.
3. **Summary request.** The treatment app asks the API, with the token, a DPoP proof, and the doctor and the purpose
   in headers (see [Endpoints](#endpoints)). The API verifies the token against the identity provider's keys, and the
   proof.
4. **National services.** The API asks the population register, then the core health record and the medication list
   at once, and answers with the summary it assembles from them.
5. **Disclosure.** After the answer, the API publishes the disclosure to Kafka, or delivers it to the citizen portal
   over HTTP with an access token of its own (see [Disclosures](#disclosures)).

The diagram leaves out the refusals and failures, which the state diagram below shows. It is written by hand, in
`docs/summary-request.puml`, as the event logs of the API don't see the sign-in or the other systems, and drawn by
`bin/draw-diagrams.sh`.

A health professional in another country asks their own country's contact point for the summary of a Norwegian
patient, which asks Norway's, this one, with `GET /Patient/$summary?identifier=…`, as the treatment app does above. In
the API, the request is an entity of the type `Patient summary request`, an inbox request deduplicated on its message
id:

![The states of a patient summary request](docs/images/com.github.thxmasj.ncpeh.PatientSummaryRequest.svg)

1. **Summary requested.** The request is refused at once, as `Summary request refused`, if the country isn't one of
   the EU and EEA states or the purpose of use isn't treatment. Otherwise the population register is asked who the
   patient is.
2. **Identifying.** A patient the register doesn't know is `Patient not identified` (404). A patient who has opted
   out of sharing their summary across borders is refused (403). A register which doesn't answer in time fails the
   request, `Identification failed` (503), as the contact point can't tell whom the summary is of. Otherwise the core
   health record and the medication list are asked, both at once.
3. **Collecting.** Each national service's reply is kept in the request's events, as `Source answered`, or, if it
   failed or didn't answer in time, `Source unavailable`. Once both have settled, in whichever session comes last, the
   summary is assembled from them, transcoded and validated:
   - `Summary disclosed`: the summary is answered, and its disclosure published, or delivered over HTTP.
   - `Partial summary disclosed`: as above, with the sections of a service that was unavailable saying so. A Warning,
     as the doctor gets less than there is.
   - `Summary invalid`: the assembled summary doesn't validate against the profiles, and is not disclosed (500).

The request is answered when it reaches Disclosed, Refused or Failed. The replies of the national services are kept
in the events of the request, which the summary is assembled from, and masked in the events of the outbox requests,
which would only repeat them.

The entity types of the API, and the events that lead from one to another:

![The entity types of the API](docs/images/com.github.thxmasj.ncpeh.er.svg)

### The summary

The summary is a FHIR `Bundle` of type `document`, whose `Composition` has the sections the
[European Patient Summary](https://build.fhir.org/ig/hl7-eu/eps/) requires: allergies and intolerances, problems,
medications, procedures and medical devices, and alerts when the patient has any. A section without entries says why
with an `emptyReason`: `nilknown` when nothing is recorded, `unavailable` when the national service didn't answer.
Procedures and devices are always `unavailable`, as the demo has no source of them. Each section has an English
narrative, which a professional's system can show as it is. The Patient is trimmed to what identifies them: identifier,
name, gender, date of birth and country.

The problems are coded in [ICPC-2](https://www.ehelse.no/kodeverk-og-terminologi/ICPC-2), which Norwegian general
practitioners use, and transcoded to ICD-10, which the receiving countries know, as a second coding. A code the demo's
table doesn't map keeps its ICPC-2 coding only. The medications are coded in ATC.

Before it is disclosed, the summary is validated with the [HAPI FHIR](https://hapifhir.io) validator against the EU
Patient Summary profiles, which are downloaded by the build from [packages.fhir.org](https://packages.fhir.org) with
their checksums. Each resource declares its profile in `meta.profile`, as the slicing of the Bundle is open and would
otherwise let a resource through unchecked. The packages hold thousands of profiles, value sets and code systems, of
which a summary needs a few hundred, so the API only reads their indexes when it starts, in under a second, and parses
each resource the first time the validator asks for it. Once it listens, it warms the validator up in the background, by
validating a summary of a patient of the stubs, which has an entry of each profile, so that the first summary asked for
needn't wait a few seconds while they are parsed. Summaries take a fraction of a second after that.

### Disclosures

A disclosure is published to the topic `ncpeh.disclosures`, keyed by the patient's identifier, so that the
disclosures of a patient are in order on one partition. It says who saw the summary, from which country and for what
purpose, and which sections it had, with no health information. Its header `message-id`, which the outbox keeps when it
sends a record again, lets the consumer deduplicate it.

The citizen portal logs each disclosure in the access log of the patient, an entity created with the first one, and
answers the log with `GET /patients/{identifier}/disclosures`. It consumes the disclosures with a consumer of its own,
or, on Azure Functions with `disclosures` set to `kafka`, where it scales to zero and the consumer would stop with it,
the Functions host consumes them with the Kafka trigger of the function named in `DISCLOSURES_FUNCTION` and posts them
to the portal, which takes them into the same Kafka inbox with `KafkaTriggerFilter` of transport-kafka (see [Deploying
to Azure](#deploying-to-azure)). A patient whose summary has never been disclosed has no log, and the lookup is answered
with 400 Bad Request, as the HTTP inbox answers any request for an entity that doesn't exist.

The portal also shows the patient their own log in a page, at `/log`, plain server-rendered HTML with no script. The
patient signs in with OpenID Connect at the identity provider, as the client `citizen-portal`, which signs them in with
the eID stub, as the treatment app signs in doctors: the authorization code flow with PKCE, and a session cookie, in a
`Citizen session` of the portal's own. The subject of the ID token is the patient's national identity number, which the
identity provider passes on from the eID, and the page shows the log of that number, and of no other patient. Someone
whose subject isn't one, such as a doctor, is refused, as the treatment app refuses a citizen. For each disclosure,
newest first, the page shows when it was disclosed, the country of treatment and the contact point that asked, the
professional with their role and organisation, the purpose, and the sections disclosed, and whether the summary was
partial. A patient without disclosures gets a message saying so.

Without Kafka, as on Azure by default, the API delivers each disclosure to the portal with `PUT /disclosures/{request}`,
a request of the HTTP outbox sent at least once: again, with a backoff, until the portal answers with 2xx, for a day at
most. It authenticates with an access token of the scope `disclosures`, which it gets from the identity provider as a
client of its own, `ncpeh-api`, with a client assertion signed by its key (`private_key_jwt`). The portal deduplicates
the deliveries on the id of the request, and logs the disclosure as it does one from Kafka. The request is told once the
portal has taken it, by `Disclosure delivered`, which the state diagram above, of the API publishing to Kafka as in
Compose, doesn't show.

## Endpoints

| Endpoint | What it does |
|---|---|
| `GET /Patient/$summary?identifier=urn:oid:2.16.578.1.12.4.1.4.1\|<11 digits>` | The summary of the patient with the national identity number, as a FHIR `Bundle` of type `document`, or an `OperationOutcome` with the reason it isn't given. |
| `GET /metadata` | The FHIR `CapabilityStatement` of the API. |
| `GET /health` | `OK` while the API runs. |

A summary request has these headers:

| Header | |
|---|---|
| `Authorization: DPoP <token>` and `DPoP: <proof>` | An access token with the scope `patient-summary` and the claim `country`, the country of the contact point asking, bound by [DPoP](https://www.rfc-editor.org/rfc/rfc9449) to its key. |
| `X-Request-Id` | The message id the request is deduplicated on: a request sent again with it gets the same answer. |
| `X-Professional-Id`, `X-Professional-Name`, `X-Professional-Role` | The health professional asking. Required. |
| `X-Professional-Organisation` | Their organisation. Optional. |
| `X-Purpose-Of-Use` | `TREAT` or `ETREAT` (emergency treatment). |

The answers:

| Status | When |
|---|---|
| 200 | The summary, whole or partial. |
| 400 | A malformed identifier, or a professional header missing. |
| 401, 403 | No valid DPoP-bound token, a token without the scope or a country, or a country or purpose the policy refuses, or a patient who opted out. |
| 404 | The population register doesn't know the patient. |
| 500 | The assembled summary isn't valid. |
| 503 | The population register didn't answer. |

## Security

The contact points of other countries are clients of the [identity provider of the backend
project](https://the-backend-project.github.io/backend/identity-provider/). Each authenticates with `private_key_jwt`, a
client assertion signed with its own key, and gets an access token bound by DPoP to that key, with its country in the
claim `country`. The API verifies the token against the identity provider's keys and the DPoP proof of each request, so
a token that leaks can't be used without the key. The country the policy checks is the one in the token, not one the
request says. These are the mechanisms [HelseID][helseid] requires of its clients in the Norwegian health sector. The
standards are OAuth 2.0 with client assertions by [RFC 7523](https://www.rfc-editor.org/rfc/rfc7523) and DPoP by
[RFC 9449](https://www.rfc-editor.org/rfc/rfc9449), and OpenID Connect for the sign-ins below.

The treatment app signs professionals in with OpenID Connect at the identity provider, and the citizen portal signs
patients in the same way. The identity provider signs both in with a stub of an eID, in `sources`, which lists the
doctors of the country of treatment and the citizens of Norway, the patients of the stubs. One stub stands in for the
eIDs of both countries, as the identity provider has one upstream provider. The subject of a citizen is their national
identity number, which the identity provider passes on as the subject of its own ID token; the portal shows the log of
that number only, and refuses a subject that isn't one, and the treatment app refuses a subject that is one. The stub
keeps nothing between the requests of a sign-in, so that any of its instances, also one started in between, can finish
it: a code carries what the token request is checked against, encrypted with a key derived from the secret of the
identity provider at the stub, and the ID tokens are signed with a key every instance is given, `EID_SIGNING_KEY`.

Beyond the tokens, the demo answers several of the risks of the [OWASP Top 10](https://owasp.org/Top10/):

- **Access control.** The country the policy checks is the one in the token. The portal shows a patient only the log
  of the national identity number in the ID token, and the treatment app refuses a citizen.
- **Injection and XSS.** The narratives of a summary come from another country's contact point and are shown in the
  doctor's browser, so the treatment app doesn't trust them: it parses them as XML, refuses a DTD, and rebuilds them of
  their text, escaped, and a few elements without attributes, rather than filtering them. Its pages have a Content
  Security Policy without script. The portal escapes what it shows.
- **Logging and monitoring.** Every lookup leaves an audit trail in the event log, with personal data masked where the
  trail doesn't need it, and refusals and failures as Warning events for the operators. A request sent again with the
  same `X-Request-Id` gets the same answer, without another disclosure.
- **Software integrity.** Maven checks every dependency and plugin against the checksums in
  `.mvn/checksums/checksums.sha256`, and CI fails on one that is missing. The FHIR packages the validator loads are
  downloaded with their SHA-256 in the POM.
- **Secrets and network.** The keys are generated locally and not committed. On Azure, the apps read their secrets
  from Key Vault, the stack's secrets are encrypted with a key there, and the apps reach the database through a
  private endpoint in the virtual network.

## MyHealth@EU today

MyHealth@EU as it runs today, under [Directive 2011/24/EU](https://eur-lex.europa.eu/eli/dir/2011/24/oj/eng), works
differently, and the demo simplifies it:

- **CDA, not FHIR.** The contact points exchange Patient Summaries as HL7 CDA documents today, found with the IHE
  profiles XCPD (patient discovery) and XCA (document query and retrieve) over SOAP. FHIR is what the European Health
  Data Space moves towards, and the demo uses the EU Patient Summary profiles of FHIR R4 in its place.
- **SAML assertions, not headers.** The professional, their role and organisation, and the purpose of use come in a
  SAML HCP identity assertion and a treatment relationship confirmation (TRC) assertion, signed by the country of
  treatment. The demo takes them from `X-Professional-*` and `X-Purpose-Of-Use` headers, which the token's country
  vouches for no more than the request does.
- **Patient identification.** The professional abroad identifies the patient with identity traits and a national
  identifier the patient shows, and the patient consents at the point of care. The demo takes the identity number
  alone.
- **Transport.** The contact points talk over mutually authenticated TLS with certificates of the eHDSI PKI. The demo
  uses DPoP-bound tokens of its own identity provider.

## Building

The libraries are released to GitHub Packages, which Maven reads with a token, as for the
[backend project](https://the-backend-project.github.io/backend/getting-started/#getting-the-libraries-from-github-packages).
ncpeh-demo reads from three repositories of it, `github` for the backend libraries, `github-transport-kafka` for the
Kafka transport and `github-deploy-azure` for [deploy-azure](https://github.com/the-backend-project/deploy-azure), so
add a server with your token for each to `~/.m2/settings.xml`. Then build and test it:

```shell
bin/start-mssql.sh   # SQL Server on port 11433, for the tests
bin/start-kafka.sh   # Kafka on port 19092, for the tests
mvn verify
```

The backend libraries are all at `backend.version`, also those the Kafka transport uses, `core`, `transport-inbox` and
`transport-outbox`, which the POM manages, as a release of transport-kafka may be built with an older release of the
backend project than ncpeh-demo uses.

After changing the entity types, the deployment to Azure, or `docs/summary-request.puml`, draw the diagrams again with
`bin/draw-diagrams.sh`.

HAPI FHIR, which validates the summaries, ships no reachability metadata for a native image, so the domain module
carries it. `FhirModelFeature` registers the FHIR R4 and R5 model for reflection when the image is built, all of it,
not only what the tests reach. The rest that HAPI FHIR needs, a few of its classes, Caffeine's and the resources it
reads, such as the FHIR packages and its messages, is in `META-INF/native-image/ca.uhn.hapi.fhir`. After upgrading HAPI
FHIR or changing the FHIR packages, build the API's image and run it with `bin/check-compose.sh`: if it fails with a
class, method or resource missing from the image, add it there.

## Running

`compose.yaml` runs the whole demo with Docker Compose: the API, the stubs, the citizen portal, the treatment app, the
[identity provider](https://the-backend-project.github.io/backend/identity-provider/), whose image a release of the
backend project publishes, a Kafka broker and SQL Server. The images of the other processes are built from the jars:

```shell
mvn package -DskipTests
bin/generate-keys.sh
docker compose up --build
```

| Port | Process |
|---|---|
| 8080 | The identity provider |
| 8081 | The API of the contact point |
| 8082 | The stubs of the national services, and of the eID of the doctors and the citizens |
| 8083 | The treatment app |
| 8084 | The access log of the citizen portal, and its page at <http://localhost:8084/log> |

Sign in as a doctor at <http://localhost:8083>, with the eID stub, and look up a summary. Or ask for one as the contact
point of Sweden, the client `ncp-se`, with `bin/NcpClient.java`, which gets a DPoP-bound token with a client assertion
and asks the API. Then see the patient's side at <http://localhost:8084/log>: sign in with the eID stub as the patient,
such as Ingrid Haugen, and the page of her access log shows who saw her summary, from where and why.
`bin/check-compose.sh`, which CI runs, does all of it.
The patients of the stubs:

| Identity number | Patient |
|---|---|
| 14835840264 | Ingrid Haugen: an allergy, problems, medications and an alert, the whole summary |
| 02918511353 | Lars Berg: no known allergies |
| 23867225269 | Opted out of sharing their summary across borders |
| 09814933366 | The medication list fails, so the summary is partial |
| 30889114491 | The core health record is too slow, so the summary is partial |
| 05856627766 | The core health record has a problem without a code, so the summary is invalid |

The processes that have a port share the network of the service `sources`, so the browser and the processes find each
other at the same addresses, as the issuer of the tokens and the URL of a DPoP proof must be the same for both.
`ncp-se` authenticates with `private_key_jwt`, so it is registered through `POST /clients` by the job
`register-clients`, as imported clients authenticate with secrets only. The passwords and secrets in `compose.yaml` are
for local use only. The keys, the signing keys of the identity provider and of the eID stub and the key of `ncp-se`, are
generated into `compose/` by `bin/generate-keys.sh`, and not committed.

The processes are native images, built with GraalVM. The API takes longest to build, minutes and around 12 GB of
memory, as its executable carries the FHIR model and packages of the validator. To build one image without Compose,
give `docker build` its `Dockerfile`, from the repository root:
`docker build -f modules/apps/portal/Dockerfile -t ncpeh-portal .`.

The identity provider's image is the one the release of the backend project of `backend.version` published, pinned by
digest in `compose.yaml`, which `bin/generate-keys.sh` and `bin/configure-azure.sh` read too, and as the default of
`identityProviderImage` in `modules/tools/deploy/Pulumi.yaml` and in the deploy module's `Settings.kt`. When raising
`backend.version`, raise it in those three places, with the digest of the index that `docker buildx imagetools inspect
ghcr.io/the-backend-project/identity-provider-api:<version>` prints. It is built for `linux/amd64` only, so on an arm64
machine, such as a Mac with Apple Silicon, Docker runs it under emulation.

CI builds each image in a job of its own, in quick build mode (`-Ob`), and a last job runs them together and checks them
with `bin/check-compose.sh`. The jars are byte for byte the same from one build to the next, as the POM sets
`project.build.outputTimestamp`, so an image is kept in the GitHub Actions cache under a hash of its `Dockerfile`, its
jars and the options of `native-image`, and is only built again when one of them changes.

## Testing

`mvn verify` tests against a real SQL Server and a real Kafka broker, not mocks of them, and CI runs it for every pull
request, with the same scripts that start them locally. The tests are at several levels:

| What | Tests |
|---|---|
| A whole summary request, through the API, with the stubs of the national services and tokens the test issues itself: whole, partial, refused and invalid summaries, a service that fails or is too slow, a request sent again, tokens without DPoP, a scope or a country, and the disclosure published to Kafka | `NcpehTest` |
| The delivery of a disclosure to the portal over HTTP, with an access token from `private_key_jwt`, again until the portal takes it | `NcpehPortalTest` |
| The assembly and transcoding of the summary of each patient of the stubs, and the validation against the profiles of European Patient Summary, also of HL7 Europe's example | `AssemblerTest`, `SummaryValidatorTest`, `PackageValidationSupportTest` |
| The stubs: the patients, the services that fail or answer too late, and the sign-in with the eID stub by the authorization code flow with PKCE, also across two instances | `SourcesTest` |
| The treatment app and the citizen portal: sign-in, sessions and sign-out, who is refused, the sanitizing of the narratives, and the access log, kept in order and once for each disclosure, from Kafka, from the Kafka trigger of Azure Functions and over HTTP | `TreatmentTest`, `PagesTest`, `PortalTest`, `PortalFunctionsTest`, `PortalHttpTest` |
| The deployment to Azure, under Pulumi's mocks: what each app gets, the network, the database and the configuration of the stack `demo` | `DeployTest`, `AppsTest`, `ConfigurationTest` |

Two checks run the whole chain, with the native images and the backend project's identity provider:
`bin/check-compose.sh` in Compose, which CI runs for every pull request (see [Running](#running)), and
`bin/check-azure.sh` in the stack on Azure, without which every deployment from `release.yml` or `deploy.yml` fails (see [Deploying a
release](#deploying-a-release)). Both ask for a summary as `ncp-se`, and see the disclosure in the patient's access
log, in the page the patient signs in to with the eID stub. `bin/check-compose.sh` also signs in as a doctor to the
treatment app and looks a summary up.

## Way of working

The work is split into issues on the [project board](https://github.com/orgs/the-backend-project/projects/1), and each
issue is solved in a branch and a pull request of its own, which closes it. `main` only takes changes through pull
requests, after review, and once the build and the tests above have passed. The README is kept in step with the code
in the same pull request, in Norwegian and English. A pull request is squash-merged, with its title, a Conventional
Commit, as the commit's title, and released and deployed if the title says it changes what the demo runs (see
[Deploying each merged pull request](#deploying-each-merged-pull-request)), by workflows that check that the
deployment answers.

## Releasing

A release publishes the images of the processes to the GitHub Container Registry, so that a deployment takes an image
built by CI for a known version instead of building one. A release is made for each pull request merged that changes
what the demo runs (see [Deploying each merged pull request](#deploying-each-merged-pull-request)), or by someone who
can write to the repository, from `main` once its build has passed, by creating a GitHub release whose tag is the
version, without a `v`. The workflow `release.yml` then publishes the images with the reusable workflow `publish.yml` of
[the-backend-project/agents](https://github.com/the-backend-project/agents#publishing-a-release), which sets the
version of the modules to the tag, builds the jars, and builds each image for `linux/amd64`, without quick build mode,
labelled with the repository and the version, and pushes it with the tool of
[publish](https://github.com/the-backend-project/publish):

| Image | Built from |
|---|---|
| `ghcr.io/the-backend-project/ncpeh-api:<version>` | `modules/apps/ncpeh/api` |
| `ghcr.io/the-backend-project/ncpeh-sources:<version>` | `modules/apps/sources` |
| `ghcr.io/the-backend-project/ncpeh-portal:<version>` | `modules/apps/portal` |
| `ghcr.io/the-backend-project/ncpeh-treatment:<version>` | `modules/apps/treatment` |

The images are built in parallel, one job each, and the summary of the release's run lists the digest of each image,
by which a deployment pins the image it runs, as a tag can be pushed again. Once the four images are published,
`release.yml` deploys the release to Azure (see [Deploying a release](#deploying-a-release)). A push which ghcr.io denies is tried again up to three
times, 30, 60 and 90 seconds later, as ghcr.io denies the first push of a new package while it sets the package up. If
an image still fails to build or push, re-run the failed jobs of the run, which build and push only their images. A package on ghcr.io is private when it is first
pushed, and the workflow's token can't change that, so after the first release an owner of the organization makes each
of the four packages public, under Package settings, Danger Zone, Change visibility, as for the images of the backend
project.

The identity provider isn't built from this repository: the backend project publishes its image with its own releases
(see [The images of a release](https://the-backend-project.github.io/backend/deployment/#the-images-of-a-release)).

### Deploying each merged pull request

A pull request merged into `main` is released and deployed if it changes what the demo runs, as its title says. The
pull requests are squash-merged with their titles as the commits' titles, which are
[Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/), such as `fix: Log the disclosure of a summary
that is refused`, and the workflow [Check the title](.github/workflows/check-title.yml) checks the title of a pull
request:

| Type | Released and deployed | Version |
|---|---|---|
| `feat` | Yes | The next minor version |
| `fix`, `perf`, `revert` | Yes | The next patch version |
| `docs`, `test`, `ci`, `build`, `refactor`, `style`, `chore` | No | |
| A title without one of the types | No, and the run warns of it | |

A breaking change, marked by `!` after the type, as in `feat!: ...`, raises the minor version below 1.0.0, and the major
version after it. Once the build of `main` passes, the workflow
[`release-merged.yml`](.github/workflows/release-merged.yml) creates the release on the commit, with the reusable
workflow `release-app.yml` of the agents repository, if the commits since the last release call for it, and the
release starts `release.yml`, which publishes the images and deploys them. So two pull requests merged one after the
other are released in order, and a `docs:` pull request merged after a `fix:` one releases the fix, once the build of
the `docs:` commit passes. The release is created with a token of the organization's GitHub App, as one created with
the workflow's own token wouldn't start `release.yml`, so the repository needs the variable `SYNC_APP_CLIENT_ID` and the
secret `SYNC_APP_PRIVATE_KEY`, which an owner of the organization sets; see
[Deploying each merged pull request](https://github.com/the-backend-project/agents#deploying-each-merged-pull-request)
in the agents repository.

## Deploying to Azure

`modules/tools/deploy` is a [Pulumi](https://www.pulumi.com) program which deploys the demo to Azure Functions, with the
`FunctionsApp` component of [deploy-azure](https://github.com/the-backend-project/deploy-azure): each process, and the
identity provider, is a function app of its own. The apps but the stubs, which keep nothing, share one Azure SQL
database, each in a schema of its own, as they do locally, and function apps of their own provision the database of each
and run its migrate admin process. The function apps are integrated with one virtual network, in which the database has
a private endpoint. The API delivers the disclosures to the portal over HTTP (see [Disclosures](#disclosures)), as a
Kafka broker would cost a fixed price. With the setting `disclosures` set to `kafka`, they go through [Event
Hubs](https://learn.microsoft.com/azure/event-hubs/azure-event-hubs-kafka-overview) instead, which speaks Kafka: the API
publishes them with the Kafka outbox, as in Compose, and the portal's Functions host consumes them with a Kafka trigger.
Read deploy-azure's README for what it deploys for each app, and how.

![The deployment to Azure](docs/images/deployment.svg)

The diagram is a UML deployment diagram, with each node named after its resource, though Azure adds a random suffix to
the names of the Key Vaults. Each app in Azure is a function app, and each app with a database has two more,
`-provision`, which provisions its database, and `-migrate`, which runs its migrate admin process, when the deploying
machine calls them. Each app, with its Key Vault, like the database's server and the virtual network, is in a resource
group of its own, which the legend names rather than drawing it. The function apps, the stubs' too, are integrated with
the network's subnet `functions`, drawn inside it, which all their outbound traffic goes through, and the database's
server has a private endpoint in its subnet `private-endpoints`, which a private DNS zone of the network resolves the
server's name to, as deploy-azure's [The virtual
network](https://github.com/the-backend-project/deploy-azure#the-virtual-network) describes. So the apps reach the
database in the network, and nothing else reaches it: the server has no public endpoint, and its Entra administrator is
a managed identity of its own, which only the function apps provisioning the database have. The deploying machine never
connects to it. The rest stays public, as deploy-azure leaves it: the apps are reached at the public URLs of their
function apps, also by each other, and their Key Vaults and storage accounts, and the Event Hubs namespace, at their
public endpoints. With `disclosures` set to `kafka`, an Event Hubs namespace, in a resource group of its own too, takes
the place of the path from the API to the portal. Left out of the diagram: each app's storage account, managed
identities, Application Insights and alerts, as deploy-azure's [What is
deployed](https://github.com/the-backend-project/deploy-azure#what-is-deployed) describes; and Azure Resource Manager,
which the deploying machine creates them all through.

What goes over the HTTPS paths:

- The contact point of another country gets a token at the identity provider, with DPoP, and asks the API for
  summaries with it.
- The treatment app signs doctors in at the identity provider, which signs them in with the eID stub. It gets a token
  as the client `ncp-se`, with DPoP, and asks the API for summaries with it.
- The patient's browser signs in to the portal's page of the access log, through the identity provider and the eID
  stub, which the diagram leaves out, as it does the doctor's browser going there.
- The API asks the national services' stubs, fetches the identity provider's keys, and gets a token as `ncpeh-api`, to
  deliver the disclosures to the portal.
- The portal signs patients in at the identity provider, as the client `citizen-portal`, redeeming their codes, and
  fetches its keys. A citizen portal of another system would look up an access log with a token of the same client,
  with the client credentials grant.
- The deploying machine registers `ncp-se` and `ncpeh-api` at the identity provider, with `compose/register-clients.sh`.

The paths from the identity provider to the treatment app and the portal are drawn because it is given their URLs, but
it only redirects the browser there, as the redirect URIs of the clients `treatment` and `citizen-portal`: it doesn't
connect.

The diagram is drawn from the Pulumi program itself, with deploy-azure's
[`DeploymentDiagram`](https://github.com/the-backend-project/deploy-azure#the-deployment-diagram), so it can't drift
from what is deployed. `bin/draw-diagrams.sh` runs the program's mode `diagram`, with the configuration of the stack
selected in `modules/tools/deploy`, or of the stack named in `DEPLOY_STACK`, under Pulumi's mocks: it creates nothing in
Azure, and needs no Docker, but it reads the configuration with `pulumi config --show-secrets`, so it needs the stack's
secrets provider, such as `PULUMI_CONFIG_PASSPHRASE`. The diagram above is of a stack with the defaults, delivering the
disclosures over HTTP. The nodes outside Azure are given in `Deploy.kt`, and `DeployTest` checks that their paths reach
the apps and the database, and that the apps reach the database at its private endpoint in the network. The icons are
Microsoft's [Azure architecture icons](https://learn.microsoft.com/azure/architecture/icons/), whose terms allow them in
architecture diagrams and documentation. Draw it again after changing the deployment.

| App | Schema of the database | Is given the URL of | Disclosures |
|---|---|---|---|
| The stubs | None | Its own, as the issuer of the eID stub | |
| The identity provider | `identity_provider` | The eID stub, which it signs doctors and patients in with, and the treatment app and the citizen portal, whose clients it imports with their redirect URIs | |
| The API | `ncpeh` | The identity provider, the national services, and the citizen portal | Delivers them to the portal over HTTP as `ncpeh-api`, or publishes them to Event Hubs with the Kafka outbox |
| The treatment app | `ncpeh_treatment` | The identity provider, and the API | |
| The citizen portal | `ncpeh_portal` | The identity provider, and its own, whose `/callback` is its redirect URI | Takes them from the API, or from its Functions host, which consumes them from Event Hubs with a Kafka trigger |

The URLs of the apps are made before the apps, so that the identity provider and the treatment app, and the portal, can
each be given the other's. An app which fetches from another when it starts, as the identity provider fetches the discovery document of
the eID stub, and the others the keys of the identity provider, is deployed after it. Once the identity provider is
deployed, `compose/register-clients.sh` registers `ncp-se` with it from the deploying machine, as in Compose, and
`ncpeh-api`, the API's client, which the API is deployed after. Each app with a database has a role of its own, which
its migrate admin process grants access to its schema, as in Compose, and users of its own, named after it. `AppsTest`
checks what each app is given, under Pulumi's mocks.

### Deploying a release

Each release is deployed to the stack `demo` by `release.yml`, once its images are published (see
[Releasing](#releasing)), and an earlier release can be deployed again by hand with the workflow `deploy.yml`. Run it
from the Actions tab, or with `gh workflow run deploy.yml`, optionally with `-f tag=<version>`. Without a tag it
deploys the latest release. Both set `release` to the release's tag, and take the identity provider's image from
`compose.yaml` at that tag, the one the release of the backend project in `backend.version` published. Then they call
the workflow
[`deploy-azure.yml`](https://github.com/the-backend-project/agents/blob/main/.github/workflows/deploy-azure.yml) of the
agents repository. That workflow logs in to Azure with OpenID Connect and to ghcr.io, sets those two in the stack's
configuration, and runs `pulumi up`, whose program finds the release's four images on ghcr.io and pins them by digest,
as a local `pulumi up` does (see [Deploying](#deploying)). It also builds the Pulumi program from the commit the
workflow is run from: the release's tag for `release.yml`, and the branch, normally `main`, for `deploy.yml`. Last, it runs `bin/check-azure.sh demo`, and the deployment fails if that check fails. The
check asks for a summary as `ncp-se`, through the deployed identity provider and API, and looks its disclosure up in the
citizen portal's access log, and in its page, signed in with the eID stub as Ingrid Haugen, as `bin/check-compose.sh`
does in Compose. It retries each step for up to 10 minutes,
because the apps scale to zero and the database pauses. The run's summary lists the release, and the stack's
outputs, the URLs of the apps.

The stack's configuration is committed, as `modules/tools/deploy/Pulumi.demo.yaml`: the keys and secrets that
`bin/configure-azure.sh` makes, encrypted with a key in Key Vault, so nothing secret is in the repository in plain text.
The release and the identity provider's image are set by each run and aren't committed. Set up once, outside the code:

1. An Owner of the Azure subscription runs deploy-azure's
   [`bin/bootstrap-github.sh`](https://github.com/the-backend-project/deploy-azure#deploying-from-github-actions) for
   this repository and the GitHub environment `azure`. It makes the Pulumi backend in Azure Blob Storage, the Key Vault
   key that encrypts the stack's secrets, and a service principal that the environment logs in as with OpenID Connect.
   It also sets the environment's variables. Consider required reviewers on the environment, as a run deploys at once.
   The script registers only the resource providers it needs itself, so register the others first, those of
   deploy-azure's [Requirements](https://github.com/the-backend-project/deploy-azure#requirements) and
   `Microsoft.AlertsManagement` (see
   [deploy-azure#51](https://github.com/the-backend-project/deploy-azure/issues/51)): without `Microsoft.Network`, the
   first deployment times out making the network.
2. The one who ran it, who has access to that state and key, makes the stack's configuration with them, logged in
   with `az login`, after `mvn package -DskipTests`, and commits it:

   ```shell
   export PULUMI_BACKEND_URL=<the variable PULUMI_BACKEND_URL of the environment azure>
   export PULUMI_SECRETS_PROVIDER=<the variable PULUMI_SECRETS_PROVIDER of the environment azure>
   pulumi login "$PULUMI_BACKEND_URL"
   bin/configure-azure.sh demo
   git add modules/tools/deploy/Pulumi.demo.yaml
   ```

   `gh variable list --env azure` lists the variables. Settings of the table below, such as `alertEmails`, go into the
   same file.
3. After the first release, an owner of the organization makes the four packages public, as [Releasing](#releasing)
   says. The deployment can find and pull them before that too, as the workflow logs in to ghcr.io with the workflow's
   token.

### Deploying

A stack of one's own is deployed from a machine, with the images of a release or those built there. The requirements are
deploy-azure's: Java, Maven, Docker, which pulls deploy-azure's image of the function apps provisioning the database,
`curl`, which calls them and the migrate function apps, the Pulumi and Azure CLIs, and the resource providers of [its
requirements](https://github.com/the-backend-project/deploy-azure#requirements), Event Hubs only with `disclosures` set
to `kafka`, in a subscription and a [region](https://github.com/the-backend-project/deploy-azure#regions) where you can
create Azure SQL servers. From the repository root:

```shell
mvn package -DskipTests
bin/configure-azure.sh demo                       # a stack named demo in swedencentral, with its keys and secrets
pulumi --cwd modules/tools/deploy --stack demo up
```

This deploys the latest release (see [Releasing](#releasing)): the Pulumi program finds the highest version that all
four images of the processes have on `ghcr.io/the-backend-project`, and pins each image by its digest, as a tag can be
pushed again, with deploy-azure's
[`Release`](https://github.com/the-backend-project/deploy-azure#deploying-a-release). Set `release` to deploy another
one, and `registry` to the owner of the packages of a fork. The deployment pulls the images for `linux/amd64`, also on
an arm64 machine. The identity provider's image is the one of `compose.yaml` (see [Running](#running)). Running
`pulumi up` again after a new release deploys the apps whose images changed, and migrates their databases.
`bin/configure-azure.sh` makes what
`bin/generate-keys.sh` makes for Compose, the signing keys of the identity provider and of the eID stub and the keys of
`ncp-se` and `ncpeh-api`, and the secrets: of the bootstrap client, of the identity provider at the eID stub, and of the clients
`treatment` and `citizen-portal`, which the identity provider imports with their BCrypt hashes. They are kept in the
stack's configuration, the keys and secrets encrypted, and only those missing are made when it is run again. Each app is
given its secrets through a Key Vault of its own, which its app settings refer to. `ncp-se` and `ncpeh-api` are
registered once for each database, so new keys of theirs in the stack's configuration aren't taken: destroy the stack to
change them. A new database, as when the server is replaced, has them registered again.

To deploy images built on the machine instead, build them before `pulumi up`:

```shell
bin/build-azure-images.sh demo
```

It builds the images of the four processes for `linux/amd64`, which Azure Functions runs, tagged `amd64`, and sets them
in the stack's configuration, as `apiImage`, `sourcesImage`, `portalImage` and `treatmentImage`, in place of the
release's. On an arm64 machine, such as a Mac with Apple Silicon, they are built under emulation, which takes long, the
API's in particular: building on an amd64 machine avoids that. An image set in the stack's configuration, local or in a
registry, is deployed as it is: `pulumi config rm` it to deploy the release's again.

Then sign in as a doctor at the treatment app, `pulumi --cwd modules/tools/deploy --stack demo stack output
treatmentUrl`, or ask for a summary as `ncp-se`:

```shell
cd modules/tools/deploy
java -cp '../../apps/ncpeh/api/target/lib/*' ../../../bin/NcpClient.java summary \
  "$(pulumi stack output identityProviderUrl --stack demo)" "$(pulumi stack output apiUrl --stack demo)" ncp-se \
  "$(pulumi config get ncpClientKey --stack demo)" 14835840264
```

`pulumi destroy` deletes it all again. A stack deployed before the apps shared a database, each with one of its own,
gets the shared one at the next `pulumi up`, which deletes the old databases with their data. A stack deployed with a
container registry, which ran the migrate admin processes in Container Instances, deletes it at the next `pulumi up`,
and moves its apps into the virtual network.

| Key | Default | Description |
|---|---|---|
| `release` | The latest | The tag of the release whose images of the processes are deployed, those of the four settings below that aren't set |
| `registry` | `the-backend-project` | The owner of the packages of the release on ghcr.io |
| `apiImage`, `sourcesImage`, `portalImage`, `treatmentImage` | The release's | The images of the processes, for `linux/amd64`: local, as `bin/build-azure-images.sh` builds them, or in a registry, which the deployment pulls them from. By default the packages `ncpeh-api`, … of the release, pinned by digest. |
| `identityProviderImage` | The one of `compose.yaml` | The image of the identity provider, for `linux/amd64`, by default the one the release of the backend project of `backend.version` published, pinned by digest |
| `apiInstanceMemory` | `4096` | Memory in MB of each instance of the API: 512, 2048 or 4096. The validator keeps the FHIR packages, a few hundred MB, in memory, and an instance with more memory has more processors. |
| `databaseAutoPauseDelay` | Azure's, 60 | Minutes without connections before the database pauses, at least 15, or `-1` to never pause. Not for a free database, whose delay Azure fixes at 60 minutes: deploy-azure refuses the stack if it is set with `databaseUseFreeLimit`. |
| `databaseUseFreeLimit` | `true` | Whether the database uses the [free Azure SQL Database offer](https://learn.microsoft.com/azure/azure-sql/database/free-offer), of which a subscription has ten. Only a database being made can be made free, so changing it on a deployed stack may fail, or take a new database. See [Costs](#costs). |
| `databaseMaxSize` | `0` | Maximum size of the database in GB, which its storage is billed by, or `0` for Azure's default, 32 GB, which is also the most a free database may have |
| `alertEmails` | `[]` | Email addresses notified of the alerts on events of severity warning, error and critical |
| `alertFrequency` | `15` | Minutes between the evaluations of the alerts, or `0` for no alerts |
| `disclosures` | `http` | How the disclosures go from the API to the portal: `http`, delivered by the API, or `kafka`, through an Event Hubs namespace, which has a fixed price |
| `professionalOrganisation` | `Karolinska University Hospital (demo)` | The organisation of the doctors of the treatment app |
| `deployerIp` | Looked up | Public IP address of the deploying machine, the only one let through to the function apps provisioning the database and running the migrate admin processes |

The keys and secrets, which `bin/configure-azure.sh` sets, are described in `Pulumi.yaml`. Pulumi requires every key `Pulumi.yaml` declares
without a default, before it runs the program, so a setting of the table without a default, such as
`databaseAutoPauseDelay`, isn't declared there. `ConfigurationTest` checks that `Pulumi.demo.yaml` sets every key
`Pulumi.yaml` requires, which the tests under Pulumi's mocks don't.

### Costs

Most of it scales to zero: the function apps cost only while they handle requests, and the database is free, within
the monthly limit of the free offer. The private endpoint of the database, and the private DNS zone of the network, have
a fixed price, and so has, with `disclosures` set to `kafka`, the Event Hubs namespace. The virtual network and the
integration of the function apps with it cost nothing. See deploy-azure's
[limitations](https://github.com/the-backend-project/deploy-azure#limitations).

What it costs, estimated from the pay-as-you-go list prices in `swedencentral` in December 2026, in US dollars, with the
defaults of the stack's configuration, not yet checked against a bill:

| What | Plan or tier | Price | A month |
|---|---|---|---|
| Azure Monitor alerts, three for each function app, every 15 minutes | | | A few dollars |
| Azure SQL Database (`ncpeh-db`) | General Purpose service tier, serverless compute tier, Gen5 hardware | Free, within the limit of the free offer | $0 |
| Azure Functions (`ncpeh-idp`, `ncpeh-sources`, `ncpeh-api`, `ncpeh-treatment`, `ncpeh-portal`, and `ncpeh-idp-migrate`, `ncpeh-api-migrate`, `ncpeh-treatment-migrate`, `ncpeh-portal-migrate`) | Flex Consumption plan | $0.000026 a GB-second, beyond the free 100,000 a month of a subscription | Usually $0 |
| Azure Private Link, the private endpoint of the database in `ncpeh-network` | | $0.01 an hour, and $0.01 a GB each way | $7.30 |
| Azure DNS, the private DNS zone `privatelink.database.windows.net` of `ncpeh-network` | | $0.50 a month, and $0.40 a million queries | $0.50 |
| Azure Virtual Network (`ncpeh-network`), with the integration of the function apps | | Free | $0 |
| Azure Key Vault, Application Insights and Azure Storage, for each function app, named after it | Key Vaults: Standard tier. Storage accounts: Standard performance tier, locally redundant | | Cents, within the 5 GB of logs a month that are free |
| Azure Event Hubs (`ncpeh-events`), one throughput unit, with `disclosures` set to `kafka` | Standard tier, the lowest with the Kafka endpoint | $0.03 an hour | $22 |

The names are those the stack gives the resources, which Pulumi adds a random suffix to in Azure. Only the apps with a
database have a migrate function app, which runs when the stack is deployed.

Unused or used, it costs around $8 to $11 a month, about $8 of it the private endpoint and the private DNS zone, the
rest the alerts, and $22 more with Event Hubs.

The free offer gives the database 100,000 vCore-seconds of compute a month, 32 GB of data and 32 GB of backups, and
resets at the start of each calendar month. A database that is up is billed for at least half a vCore, so the
vCore-seconds last some 55 hours of it being up. It pauses 60 minutes after its last connection, which Azure fixes for a
free database, so a session of half an hour takes some 90 minutes of it. Deploying takes some too, as provisioning and
the migrate admin processes connect. When the vCore-seconds are used up, the database pauses until the next month, and
the demo with it, as every app but the stubs keeps its state there. A subscription has ten free databases, and the
region of its first one is that of all of them. The free offer has no SLA, keeps the backups for seven days, and can
only be given to a database when it is made, so changing `databaseUseFreeLimit` on a deployed stack may fail, or take a
new database, without the data. Without it, the database costs $0.29 an hour while it is up, for half a vCore, up to
$210 a month if it never pauses, and up to $4.40 a month for 32 GB of storage. Check the [pricing
calculator](https://azure.microsoft.com/pricing/calculator/) for current prices.

### Tried in Azure

`deploy.yml` has deployed release 0.1.4 to the stack `demo`, with the disclosures delivered over HTTP, and
`bin/check-azure.sh` passed in it. The deployed identity provider and API, in their native images, answered a summary to
`ncp-se`, the API delivered the disclosure to the portal with an access token of the identity provider, and the portal
showed it in the access log and its page. It was the first deployment with deploy-azure 0.9, which made the server's own
managed identity its Entra administrator: that replaced the server, and with it the database, so the stack's data
started anew. The function apps provisioning the database of each app provisioned it, as the server administrator, in 2
to 4 s each, the migrate function apps migrated the schemas, and `ncp-se` and `ncpeh-api` were registered again. Two of
the four new provisioning function apps failed to take their packages at first, as their storage roles hadn't applied
yet (see [deploy-azure#55](https://github.com/the-backend-project/deploy-azure/issues/55)), and the run succeeded
when run again. With 0.1.2, a doctor has also signed in at the treatment app, through the
identity provider and the eID stub, and looked up a summary, and the identity provider's migration ran while the paused
database resumed, which took 52 s. The apps reached the database through its private endpoint, their Key Vault
references, and each other's public URLs.

Once the apps had had no requests for a while, `bin/measure-azure-cold-start.sh` asked for summaries as the contact
point of Sweden, without the treatment app. With the database online, after 10 minutes, the token took 3.5 s, and the
first summary 8.9 s: about 3 s went to Flex Consumption starting an instance of the API and its Functions host, 1 s to
the API starting to listen, and 4.8 s to the warm-up of the validator, which the summary waited for (see [Gaps](#gaps)).
With the database paused, the identity provider waited about 50 s for it to resume, and the first summary then took
10–14 s, which a client with a shorter timeout gives up before. Later summaries took 0.5–0.9 s. The API's instance, with
its Functions host, used about 1 GB of the 4096 MB of `apiInstanceMemory`. A free database pauses after 60 minutes
without connections; without the free offer, setting `databaseAutoPauseDelay` to `-1` keeps the database running, at the
price of its compute. [#82](https://github.com/the-backend-project/ncpeh-demo/issues/82) is about shortening the cold
start, and building the warmed validator into the native image, the next step in
[#44](https://github.com/the-backend-project/ncpeh-demo/issues/44), would take the warm-up out of it.

The treatment app and the portal start without waiting for the database, and a thread connects to it until it
answers, which resumes it. If they are still waiting for it when they start listening, after 3 s, they answer the pages
a browser asks for with 503 and a page saying that the system is starting up again, with an estimate of the seconds
left of a minute, which reloads itself every 5 seconds, without script. The page is an inbox request not stored, on an
entity type not stored, so the state machine answers it without the database. Other requests wait for a connection,
for 2 s until the database has answered. This hasn't been tried in Azure yet.

## Gaps

- **Not MyHealth@EU as it runs today.** See [MyHealth@EU today](#myhealtheu-today).
- **The national services are stubs**, with a handful of made-up patients, and the eID is a stub too: one, for the
  professionals of the country of treatment and the citizens of Norway alike, as the identity provider has one upstream
  provider, where each country would have an eID of its own. As the stub remembers no code, a code can be redeemed
  more than once within its 60 seconds, which a real eID must refuse.
- **Transcoding** maps only the few ICPC-2 codes of the demo's patients, from a table in the code rather than a
  terminology server.
- **A summary right after the start is slower**: the validator is warmed up after the API starts listening, about half
  of it HAPI FHIR parsing all of FHIR R4's own definitions to find its types. In Compose, in the native image a release
  builds, the API listens after about a second, and the warm-up takes 2.4–3.0 s, with 1 CPU as with 12, as it runs on
  one thread, and about 5.5 s with 512 MB, where it is short of memory. On the JVM it takes 3–4 s. A summary asked for
  as soon as the API answers `/health` waits for what is still to be parsed, and is answered as the warm-up ends, after
  2.7–5.4 s, or 8 s with 1 CPU and 512 MB. Once warmed, a summary takes 0.2–1.1 s, the first as the later ones, and the
  API takes about 550 MB. This matters where the API is started on demand, as in Azure Functions, where the warm-up took
  4.3–4.8 s, and the first summary after a cold start 9–14 s (see [Tried in Azure](#tried-in-azure)).
- **Procedures and medical devices** are always unavailable, as there is no source of them.
- **No translation**: the narratives and displays are in English, and the receiving country's language isn't asked
  for.

[helseid]: https://utviklerportal.nhn.no/informasjonstjenester/helseid/protokoller-og-sikkerhetsprofil/sikkerhetsprofil/docs/sikkerhetskrav_enmd
