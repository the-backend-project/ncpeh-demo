# ncpeh-demo

[Read in English](README.en.md)

<sub>Powered by [The Backend Project](https://the-backend-project.github.io/backend/)</sub>

**Hva det er:** en demo av et nasjonalt kontaktpunkt for e-helse (NCPeH) for Norge, som pasientenes hjemland (country of
affiliation), slik [det europeiske
helsedataområdet](https://health.ec.europa.eu/ehealth-digital-health-and-care/european-health-data-space-regulation-ehds_en)
(EHDS) skal gjøre det. Etter EHDS-forordningen, [forordning (EU)
2025/327](https://eur-lex.europa.eu/eli/reg/2025/327/oj/eng), utveksler kontaktpunktene Patient Summary for pasientene
sine gjennom
[MyHealth@EU](https://health.ec.europa.eu/ehealth-digital-health-and-care/electronic-cross-border-health-services_en)
fra 26. mars 2029, i det europeiske utvekslingsformatet for elektroniske pasientjournaler (artikkel 15), og hver pasient
har rett til å se hvem som har hatt tilgang til opplysningene deres (artikkel 9). Demoen deler Patient Summary for
norske pasienter med helsepersonell i andre land som [FHIR R4](https://hl7.org/fhir/R4/)-dokumenter etter HL7 Europes
profiler i [European Patient Summary](https://build.fhir.org/ig/hl7-eu/eps/), laget for det formatet, og viser hver
pasient hvem som har sett deres.

> **Ikke det som er i drift i dag.** MyHealth@EU slik det er i drift i dag, etter pasientrettighetsdirektivet, [direktiv
> 2011/24/EU](https://eur-lex.europa.eu/eli/dir/2011/24/oj/eng), utveksler CDA-dokumenter over IHE XCPD og XCA, med
> SAML-assertions og sertifikater fra eHDSI-PKI-en (se [MyHealth@EU i dag](#myhealtheu-i-dag)). Demoen er heller ikke
> Norges kontaktpunkt, eller koblet til MyHealth@EU: de nasjonale tjenestene og eID-en er stubber med oppdiktede
> pasienter (se [Begrensninger](#begrensninger)).

## Prøv den

> ⚠️ **Advarsel**
>
> Systemet går i dvale etter en periode med inaktivitet, og det tar da omtrent et minutt før det svarer. Behandlingsappen
> og innbyggerportalen viser i mellomtiden en side som sier at systemet starter opp igjen, med hvor lenge det
> anslagsvis tar, og laster seg selv på nytt til systemet svarer.

Du er lege i Sverige. Åpne behandlingsappen på <https://ncpeh-treatment-i9h195fc.azurewebsites.net>, eller på
<http://localhost:8083> i [Compose](#kjøring):

1. **Sign in**, og velg en av de oppdiktede legene i den svenske eID-stubben. Det er ikke noe passord.
2. Slå opp **14835840264**, Ingrid Haugen, for hele sammendraget hennes.
3. Se pasientens side: åpne innsynsloggen i innbyggerportalen, på
   <https://ncpeh-portal-rxxgneqz.azurewebsites.net/log>, eller <http://localhost:8084/log>, og logg inn i eID-stubben
   som Ingrid Haugen. Loggen hennes viser hvem som så, fra hvor og hvorfor.
4. Slå opp de andre pasientene, og se hva legen får:
   - **02918511353**, Lars Berg: et sammendrag uten kjente allergier.
   - **23867225269**: et avslag, siden pasienten har reservert seg mot å dele sammendraget over landegrensene.
   - **09814933366**: et delvis sammendrag, siden legemiddellisten feiler.
   - **30889114491**: et delvis sammendrag, siden kjernejournalen er for treg.
   - **05856627766**: et ugyldig sammendrag, som ikke utleveres, siden kjernejournalen har et problem uten kode.

## Hva demoen viser

- **Hvert oppslag etterlater et revisjonsspor.** Kontaktpunktet husker hvem som spurte etter hvilken pasients
  sammendrag, fra hvilket land og med hvilket formål, hvilke nasjonale tjenester som svarte, og hva som ble utlevert,
  eller hvorfor ikke. Personopplysninger er maskert der sporet ikke trenger dem, og avslag, feil og nasjonale tjenester
  som ikke svarer, er advarsler for driften.
- **Legen får svar selv om en tjeneste svikter.** De nasjonale tjenestene, her stubber av Folkeregisteret,
  Kjernejournal og Pasientens legemiddelliste, spørres med kort tidsavbrudd. En tjeneste som feiler eller er treg,
  får ikke oppslaget til å feile: legen får det som finnes, og sammendraget sier hvilke opplysninger som mangler.
- **Bare den som har nøkkelen, får spørre.** Kontaktpunktet i et annet land autentiserer seg med en client assertion
  signert med sin egen nøkkel, og får et tilgangstoken bundet til den nøkkelen med DPoP, slik [HelseID][helseid] krever
  av klientene sine. Et token som lekker, kan ikke brukes uten nøkkelen, og landet som spør, er det tokenet sier, ikke
  det forespørselen oppgir. Leger og pasienter logger inn med eID (se [Sikkerhet](#sikkerhet)).
- **Pasienten ser hvem som har sett**, som artikkel 9 i EHDS-forordningen gir dem rett til. Hver utlevering føres i en
  innsynslogg i en innbyggerportal, der pasienten logger inn med eID og ser hvem som så sammendraget, fra hvor og
  hvorfor.

Resten av README-en er for utviklere: hvordan demoen er bygget, kjøres og rulles ut.

## Slik er den bygget

Demoen er skrevet i Kotlin, for Java 25, på bibliotekene til [The Backend
Project](https://the-backend-project.github.io/backend/), med
[HTTP-innboksen](https://the-backend-project.github.io/backend/http-inbox/),
[HTTP-utboksen](https://the-backend-project.github.io/backend/http-outbox/) og Kafka-transporten i
[transport-kafka](https://github.com/the-backend-project/transport-kafka):

- API-et er et FHIR R4-API: operasjonen `$summary` svarer med en `Bundle` av typen `document`, eller et
  `OperationOutcome`, og `GET /metadata` med et `CapabilityStatement` (se [Endepunkter](#endepunkter)). Sammendraget
  bygges og valideres med [HAPI FHIR](https://hapifhir.io), et Java-bibliotek.
- Revisjonssporet er hendelsesloggen. Hvert oppslag er en entitet, der hendelsene sier hva som skjedde, og avslag,
  feil og nasjonale tjenester som ikke er tilgjengelige, er Warning-hendelser, for driftens dashbord.
- De nasjonale tjenestene spørres med utboksforespørsler som sendes høyst én gang.
- Utleveringene publiseres til Kafka av Kafka-utboksen, og innbyggerportalen konsumerer dem med Kafka-innboksen. I
  Azure leverer API-et dem i stedet til portalen over HTTP, med HTTP-utboksen, slik at utrullingen slipper en
  Kafka-broker (se [Utleveringer](#utleveringer)).

## Moduler

ncpeh-demo er lagt opp som [backend-prosjektet](https://the-backend-project.github.io/backend/modules/): modulene ligger
i `modules/`, kontaktpunktet og systemene det snakker med i `modules/apps`, og det bygget kjører i tillegg, i
`modules/tools`. Kontaktpunktet består av en modul for domenet og en modul for prosessen, slik
[appene i backend-prosjektet](https://the-backend-project.github.io/backend/apps/#modules-of-an-app) gjør. Hver prosess
er et image for seg, et native image bygget av `Dockerfile` i modulen.

```
modules/apps/
  ncpeh/        kontaktpunktet
    domain/     ncpeh-domain: forespørslene om sammendrag, de nasjonale tjenestene, sammenstilling, omkoding og
                validering av sammendragene, et bibliotek uten main-klasse
    api/        ncpeh-api: FHIR-API-et til kontaktpunktet, og migreringen av skjemaet
    database/   SQL-en som setter opp den lokale databasen, som compose.yaml kjører
  sources/      ncpeh-sources: stubber av de nasjonale tjenestene, Folkeregisteret, Kjernejournal og
                Pasientens legemiddelliste, og av eID-en som helsepersonell og pasienter logger inn med
  portal/       ncpeh-portal: innsynsloggene til en innbyggerportal, ført fra utleveringene fra API-et, som
                pasienter logger inn på
  treatment/    ncpeh-treatment: webappen til helsepersonell i utlandet, som slår opp sammendrag gjennom API-et
modules/tools/
  diagrams/     ncpeh-diagrams: tegner diagrammene av entitetstypene under, og sekvensdiagrammet av en forespørsel
                om et sammendrag fra docs/summary-request.puml, til docs/images, kjøres av bin/draw-diagrams.sh
  deploy/       ncpeh-deploy: Pulumi-programmet som ruller ut demoen til Azure Functions, se Utrulling til Azure,
                og som også tegner utrullingsdiagrammet
```

Portalen og behandlingsappen står for egne systemer: de er ikke avhengige av domenet, bare av det kontaktpunktet
publiserer og svarer.

## En forespørsel om et sammendrag

En lege i Sverige logger inn i behandlingsappen og slår opp sammendraget til en norsk pasient, på tvers av systemene i
demoen:

![En lege som logger inn og ber om et pasientsammendrag](docs/images/summary-request.svg)

1. **Innlogging.** Behandlingsappen logger legen inn hos identitetsleverandøren, med autorisasjonskodeflyten med PKCE,
   og identitetsleverandøren logger dem inn med eID-stubben. Behandlingsappen løser inn koden mot et ID-token, og
   holder en øktcookie.
2. **Token.** Behandlingsappen henter et tilgangstoken som Sveriges kontaktpunkt, klienten `ncp-se`, med en
   klientpåstand og DPoP. Den henter det i bakgrunnen, før oppslagene, og det neste før det utløper.
3. **Forespørsel om sammendraget.** Behandlingsappen spør API-et, med tokenet, et DPoP-bevis, og legen og formålet i
   headere (se [Endepunkter](#endepunkter)). API-et verifiserer tokenet mot identitetsleverandørens nøkler, og beviset.
4. **Nasjonale tjenester.** API-et spør folkeregisteret, så kjernejournalen og legemiddellisten samtidig, og svarer med
   sammendraget det setter sammen av dem.
5. **Utlevering.** Etter svaret publiserer API-et utleveringen til Kafka, eller leverer den til innbyggerportalen over
   HTTP med et tilgangstoken av sitt eget (se [Utleveringer](#utleveringer)).

Diagrammet utelater avvisningene og feilene, som tilstandsdiagrammet under viser. Det er skrevet for hånd, i
`docs/summary-request.puml`, ettersom hendelsesloggene til API-et ikke ser innloggingen eller de andre systemene, og
tegnes av `bin/draw-diagrams.sh`.

Helsepersonell i et annet land spør sitt eget lands kontaktpunkt om sammendraget til en norsk pasient, og det spør
Norges, dette, med `GET /Patient/$summary?identifier=…`, slik behandlingsappen gjør over. I API-et er forespørselen en
entitet av typen `Patient summary request`, en innboksforespørsel deduplisert på meldings-id-en:

![Tilstandene til en forespørsel om et sammendrag](docs/images/com.github.thxmasj.ncpeh.PatientSummaryRequest.svg)

1. **Summary requested.** Forespørselen avslås straks, som `Summary request refused`, hvis landet ikke er en av EU- og
   EØS-statene, eller formålet ikke er behandling. Ellers spørres folkeregisteret om hvem pasienten er.
2. **Identifying.** En pasient registeret ikke kjenner, er `Patient not identified` (404). En pasient som har reservert
   seg mot å dele sammendraget over landegrensene, avslås (403). Svarer ikke registeret i tide, feiler forespørselen,
   `Identification failed` (503), siden kontaktpunktet ikke kan vite hvem sammendraget gjelder. Ellers spørres
   kjernejournalen og legemiddellisten, begge samtidig.
3. **Collecting.** Svaret fra hver nasjonal tjeneste tas vare på i hendelsene til forespørselen, som `Source answered`,
   eller, hvis den feilet eller ikke svarte i tide, `Source unavailable`. Når begge er avgjort, i den sesjonen som
   kommer sist, settes sammendraget sammen av dem, omkodes og valideres:
   - `Summary disclosed`: sammendraget besvares, og utleveringen publiseres, eller leveres over HTTP.
   - `Partial summary disclosed`: som over, der seksjonene til en tjeneste som ikke var tilgjengelig, sier det. En
     Warning, siden legen får mindre enn det som finnes.
   - `Summary invalid`: det sammensatte sammendraget validerer ikke mot profilene, og utleveres ikke (500).

Forespørselen besvares når den når Disclosed, Refused eller Failed. Svarene fra de nasjonale tjenestene tas vare på i
hendelsene til forespørselen, som sammendraget settes sammen av, og maskeres i hendelsene til utboksforespørslene, som
bare ville gjentatt dem.

Entitetstypene til API-et, og hendelsene som fører fra den ene til den andre:

![Entitetstypene til API-et](docs/images/com.github.thxmasj.ncpeh.er.svg)

### Sammendraget

Sammendraget er en FHIR-`Bundle` av typen `document`, der `Composition` har seksjonene
[European Patient Summary](https://build.fhir.org/ig/hl7-eu/eps/) krever: allergier og intoleranser, problemer,
legemidler, prosedyrer og medisinsk utstyr, og varsler når pasienten har noen. En seksjon uten oppføringer sier hvorfor
med en `emptyReason`: `nilknown` når ingenting er registrert, `unavailable` når den nasjonale tjenesten ikke svarte.
Prosedyrer og utstyr er alltid `unavailable`, siden demoen ikke har noen kilde for dem. Hver seksjon har en engelsk
narrativ, som systemet til helsepersonellet kan vise som den er. Patient er kortet ned til det som identifiserer
pasienten: identifikator, navn, kjønn, fødselsdato og land.

Problemene er kodet i [ICPC-2](https://www.ehelse.no/kodeverk-og-terminologi/ICPC-2), som norske fastleger bruker, og
omkodet til ICD-10, som mottakerlandene kjenner, som en andre koding. En kode demoens tabell ikke har, beholder bare
ICPC-2-kodingen. Legemidlene er kodet i ATC.

Før det utleveres, valideres sammendraget med validatoren i [HAPI FHIR](https://hapifhir.io) mot profilene i EU Patient
Summary, som bygget laster ned fra [packages.fhir.org](https://packages.fhir.org) med sjekksummene. Hver ressurs oppgir
profilen sin i `meta.profile`, siden slicingen av Bundle er åpen og ellers ville sluppet en ressurs gjennom uten
kontroll. Pakkene har tusenvis av profiler, verdisett og kodesystemer, og et sammendrag trenger noen hundre av dem, så
API-et leser bare indeksene deres når det starter, på under et sekund, og parser hver ressurs første gang validatoren
ber om den. Når det lytter, varmer det opp validatoren i bakgrunnen, ved å validere et sammendrag av en pasient fra
stubbene, som har en oppføring av hver profil, så det første sammendraget som etterspørres, ikke trenger å vente noen
sekunder mens de parses. Etter det tar sammendragene en brøkdel av et sekund.

### Utleveringer

En utlevering publiseres til topicen `ncpeh.disclosures`, med pasientens identifikator som nøkkel, slik at utleveringene
for en pasient ligger i rekkefølge på én partisjon. Den sier hvem som så sammendraget, fra hvilket land og med hvilket
formål, og hvilke seksjoner det hadde, uten helseopplysninger. Headeren `message-id`, som utboksen beholder når den
sender en record på nytt, lar konsumenten deduplisere den.

Innbyggerportalen fører hver utlevering i pasientens innsynslogg, en entitet som opprettes med den første, og svarer
med loggen på `GET /patients/{identifier}/disclosures`. Den konsumerer utleveringene med en egen konsument, eller, i
Azure Functions med `disclosures` satt til `kafka`, der den skalerer til null og konsumenten ville stoppet med den,
konsumerer Functions-verten dem med Kafka-triggeren til funksjonen som er navngitt i `DISCLOSURES_FUNCTION`, og poster
dem til portalen, som tar dem inn i den samme Kafka-innboksen med `KafkaTriggerFilter` fra transport-kafka (se
[Utrulling til Azure](#utrulling-til-azure)). En pasient hvis sammendrag aldri er utlevert, har ingen logg, og oppslaget
besvares med 400 Bad Request, slik HTTP-innboksen svarer på enhver forespørsel om en entitet som ikke finnes.

Portalen viser også pasienten sin egen logg på en side, på `/log`, ren HTML laget på serveren, uten skript.
Pasienten logger inn med OpenID Connect hos identitetsleverandøren, som klienten `citizen-portal`, som logger dem inn
med eID-stubben, slik behandlingsappen logger inn leger: autorisasjonskodeflyten med PKCE, og en sesjonscookie, i en
`Citizen session` som er portalens egen. Subjektet i ID-tokenet er pasientens fødselsnummer, som identitetsleverandøren
sender videre fra eID-en, og siden viser loggen til det nummeret, og ikke til noen annen pasient. Den som har et
subjekt som ikke er et fødselsnummer, for eksempel en lege, avvises, slik behandlingsappen avviser en innbygger. For
hver utlevering, den nyeste først, viser siden når den ble utlevert, behandlingslandet og kontaktpunktet som spurte,
helsepersonellet med rolle og organisasjon, formålet og seksjonene som ble utlevert, og om sammendraget var delvis. En
pasient uten utleveringer får en melding om det.

Uten Kafka, som i Azure som standard, leverer API-et hver utlevering til portalen med `PUT /disclosures/{request}`, en
forespørsel fra HTTP-utboksen som sendes minst én gang: på nytt, med backoff, til portalen svarer med 2xx, i høyst et
døgn. Den autentiserer seg med et tilgangstoken med scopet `disclosures`, som den får fra identitetsleverandøren som en
egen klient, `ncpeh-api`, med en client assertion signert med nøkkelen sin (`private_key_jwt`). Portalen dedupliserer
leveringene på id-en til forespørselen, og fører utleveringen slik den fører en fra Kafka. Forespørselen får vite når
portalen har tatt den, med `Disclosure delivered`, som tilstandsdiagrammet over, av API-et som publiserer til Kafka slik
som i Compose, ikke viser.

## Endepunkter

| Endepunkt | Hva det gjør |
|---|---|
| `GET /Patient/$summary?identifier=urn:oid:2.16.578.1.12.4.1.4.1\|<11 sifre>` | Sammendraget til pasienten med fødselsnummeret, som en FHIR-`Bundle` av typen `document`, eller et `OperationOutcome` med grunnen til at det ikke gis. |
| `GET /metadata` | FHIR-`CapabilityStatement` for API-et. |
| `GET /health` | `OK` mens API-et kjører. |

En forespørsel om et sammendrag har disse headerne:

| Header | |
|---|---|
| `Authorization: DPoP <token>` og `DPoP: <proof>` | Et tilgangstoken med scopet `patient-summary` og claimet `country`, landet til kontaktpunktet som spør, bundet til nøkkelen dets med [DPoP](https://www.rfc-editor.org/rfc/rfc9449). |
| `X-Request-Id` | Meldings-id-en forespørselen dedupliseres på: en forespørsel som sendes på nytt med den, får det samme svaret. |
| `X-Professional-Id`, `X-Professional-Name`, `X-Professional-Role` | Helsepersonellet som spør. Påkrevd. |
| `X-Professional-Organisation` | Organisasjonen deres. Valgfri. |
| `X-Purpose-Of-Use` | `TREAT` eller `ETREAT` (akuttbehandling). |

Svarene:

| Status | Når |
|---|---|
| 200 | Sammendraget, helt eller delvis. |
| 400 | En ugyldig identifikator, eller en manglende header om helsepersonellet. |
| 401, 403 | Ingen gyldig DPoP-bundet token, et token uten scopet eller et land, et land eller formål policyen avslår, eller en pasient som har reservert seg. |
| 404 | Folkeregisteret kjenner ikke pasienten. |
| 500 | Det sammensatte sammendraget er ikke gyldig. |
| 503 | Folkeregisteret svarte ikke. |

## Sikkerhet

Kontaktpunktene i andre land er klienter av [identitetsleverandøren i
backend-prosjektet](https://the-backend-project.github.io/backend/identity-provider/). Hvert autentiserer seg med
`private_key_jwt`, en client assertion signert med sin egen nøkkel, og får et tilgangstoken bundet til den nøkkelen med
DPoP, med landet i claimet `country`. API-et verifiserer tokenet mot nøklene til identitetsleverandøren, og DPoP-beviset
i hver forespørsel, så et token som lekker, kan ikke brukes uten nøkkelen. Landet policyen sjekker, er det i tokenet,
ikke et forespørselen oppgir. Det er de samme mekanismene som [HelseID][helseid] krever av klientene sine i den norske
helsesektoren. Standardene er OAuth 2.0 med client assertions etter
[RFC 7523](https://www.rfc-editor.org/rfc/rfc7523) og DPoP etter [RFC 9449](https://www.rfc-editor.org/rfc/rfc9449), og
OpenID Connect for innloggingene under.

Behandlingsappen logger inn helsepersonell med OpenID Connect hos identitetsleverandøren, og innbyggerportalen logger
inn pasienter på samme måte. Identitetsleverandøren logger inn begge med en stubb av en eID, i `sources`, som viser
legene i behandlingslandet og innbyggerne i Norge, pasientene i stubbene. Én stubb står for eID-ene i begge land, fordi
identitetsleverandøren har én oppstrøms leverandør. Subjektet til en innbygger er fødselsnummeret, som
identitetsleverandøren sender videre som subjektet i sitt eget ID-token; portalen viser bare loggen til det nummeret, og
avviser et subjekt som ikke er et fødselsnummer, og behandlingsappen avviser et subjekt som er det. Stubben husker
ingenting mellom forespørslene i en innlogging, så enhver av instansene dens, også en som startet underveis, kan fullføre
den: en kode bærer det token-forespørselen sjekkes mot, kryptert med en nøkkel avledet av hemmeligheten til
identitetsleverandøren hos stubben, og ID-tokenene signeres med en nøkkel hver instans får, `EID_SIGNING_KEY`.

Utover tokenene svarer demoen på flere av risikoene i [OWASP Top 10](https://owasp.org/Top10/):

- **Tilgangskontroll.** Landet policyen sjekker, er det i tokenet. Portalen viser en pasient bare loggen til
  fødselsnummeret i ID-tokenet, og behandlingsappen avviser en innbygger.
- **Injeksjon og XSS.** Narrativene i et sammendrag kommer fra et annet lands kontaktpunkt og vises i legens
  nettleser, så behandlingsappen stoler ikke på dem: den parser dem som XML, avviser en DTD, og bygger dem opp igjen av
  teksten, escapet, og noen få elementer uten attributter, i stedet for å filtrere dem. Sidene har en Content Security
  Policy uten script. Portalen escaper det den viser.
- **Logging og overvåking.** Hvert oppslag etterlater et revisjonsspor i hendelsesloggen, der personopplysninger er
  maskert der sporet ikke trenger dem, og avslag og feil er Warning-hendelser for driften. En forespørsel som sendes på
  nytt med samme `X-Request-Id`, får det samme svaret, uten en ny utlevering.
- **Integriteten til programvaren.** Maven sjekker hver avhengighet og plugin mot sjekksummene i
  `.mvn/checksums/checksums.sha256`, og CI feiler på en som mangler. FHIR-pakkene validatoren laster, lastes ned med
  SHA-256-summene sine i POM-en.
- **Hemmeligheter og nettverk.** Nøklene genereres lokalt og committes ikke. I Azure leser appene hemmelighetene sine
  fra Key Vault, stackens hemmeligheter er kryptert med en nøkkel der, og appene når databasen gjennom et privat
  endepunkt i det virtuelle nettverket.

## MyHealth@EU i dag

MyHealth@EU slik det er i drift i dag, etter [direktiv 2011/24/EU](https://eur-lex.europa.eu/eli/dir/2011/24/oj/eng),
virker annerledes, og demoen forenkler det:

- **CDA, ikke FHIR.** Kontaktpunktene utveksler i dag Patient Summary som HL7 CDA-dokumenter, funnet med IHE-profilene
  XCPD (patient discovery) og XCA (document query and retrieve) over SOAP. FHIR er det European Health Data Space
  beveger seg mot, og demoen bruker profilene i EU Patient Summary for FHIR R4 i stedet.
- **SAML-assertions, ikke headere.** Helsepersonellet, rollen og organisasjonen deres, og formålet kommer i en SAML HCP
  identity assertion og en treatment relationship confirmation (TRC) assertion, signert av behandlingslandet. Demoen
  tar dem fra headerne `X-Professional-*` og `X-Purpose-Of-Use`, som landet i tokenet ikke går god for mer enn
  forespørselen gjør.
- **Identifisering av pasienten.** Helsepersonellet i utlandet identifiserer pasienten med identitetsopplysninger og en
  nasjonal identifikator pasienten viser fram, og pasienten samtykker der hen behandles. Demoen tar bare
  fødselsnummeret.
- **Transport.** Kontaktpunktene snakker over gjensidig autentisert TLS med sertifikater fra eHDSI-PKI-en. Demoen bruker
  DPoP-bundne tokener fra sin egen identitetsleverandør.

## Bygging

Bibliotekene utgis til GitHub Packages, som Maven leser med et token, som for
[backend-prosjektet](https://the-backend-project.github.io/backend/getting-started/#getting-the-libraries-from-github-packages).
ncpeh-demo leser fra tre repositorier der, `github` for backend-bibliotekene, `github-transport-kafka` for
Kafka-transporten og `github-deploy-azure` for [deploy-azure](https://github.com/the-backend-project/deploy-azure), så
legg til en server med tokenet ditt for hvert av dem i `~/.m2/settings.xml`. Bygg og test deretter:

```shell
bin/start-mssql.sh   # SQL Server på port 11433, for testene
bin/start-kafka.sh   # Kafka på port 19092, for testene
mvn verify
```

Backend-bibliotekene er alle i `backend.version`, også dem Kafka-transporten bruker, `core`, `transport-inbox` og
`transport-outbox`, som POM-en styrer, siden en release av transport-kafka kan være bygget med en eldre release av
backend-prosjektet enn ncpeh-demo bruker.

Tegn diagrammene på nytt med `bin/draw-diagrams.sh` etter å ha endret entitetstypene, utrullingen til Azure eller
`docs/summary-request.puml`.

HAPI FHIR, som validerer sammendragene, har ingen reachability metadata for et native image, så domenemodulen har dem.
`FhirModelFeature` registrerer FHIR-modellen for R4 og R5 for refleksjon når imaget bygges, hele modellen, ikke bare det
testene når. Resten HAPI FHIR trenger, noen av klassene dets, Caffeines, og ressursene det leser, som FHIR-pakkene og
meldingene dets, ligger i `META-INF/native-image/ca.uhn.hapi.fhir`. Etter å ha oppgradert HAPI FHIR eller endret
FHIR-pakkene, bygg imaget til API-et og kjør det med `bin/check-compose.sh`: feiler det med en klasse, metode eller
ressurs som mangler i imaget, legg den til der.

## Kjøring

`compose.yaml` kjører hele demoen med Docker Compose: API-et, stubbene, innbyggerportalen, behandlingsappen,
[identitetsleverandøren](https://the-backend-project.github.io/backend/identity-provider/), der imaget publiseres av en
release av backend-prosjektet, en Kafka-broker og SQL Server. Imagene til de andre prosessene bygges fra jar-ene:

```shell
mvn package -DskipTests
bin/generate-keys.sh
docker compose up --build
```

| Port | Prosess |
|---|---|
| 8080 | Identitetsleverandøren |
| 8081 | API-et til kontaktpunktet |
| 8082 | Stubbene av de nasjonale tjenestene, og av eID-en til legene og innbyggerne |
| 8083 | Behandlingsappen |
| 8084 | Innsynsloggen til innbyggerportalen, og siden dens på <http://localhost:8084/log> |

Logg inn som lege på <http://localhost:8083>, med eID-stubben, og slå opp et sammendrag. Eller spør etter et som
kontaktpunktet i Sverige, klienten `ncp-se`, med `bin/NcpClient.java`, som får et DPoP-bundet token med en client
assertion og spør API-et. Se så pasientens side på <http://localhost:8084/log>: logg inn med eID-stubben som pasienten,
for eksempel Ingrid Haugen, og siden med innsynsloggen hennes viser hvem som så sammendraget hennes, hvorfra og hvorfor. `bin/check-compose.sh`, som CI kjører, gjør alt
dette. Pasientene i stubbene:

| Fødselsnummer | Pasient |
|---|---|
| 14835840264 | Ingrid Haugen: en allergi, problemer, legemidler og et varsel, hele sammendraget |
| 02918511353 | Lars Berg: ingen kjente allergier |
| 23867225269 | Har reservert seg mot å dele sammendraget over landegrensene |
| 09814933366 | Legemiddellisten feiler, så sammendraget er delvis |
| 30889114491 | Kjernejournalen er for treg, så sammendraget er delvis |
| 05856627766 | Kjernejournalen har et problem uten kode, så sammendraget er ugyldig |

Prosessene som har en port, deler nettverket til tjenesten `sources`, så nettleseren og prosessene finner hverandre på
de samme adressene, siden utstederen av tokenene og URL-en i et DPoP-bevis må være de samme for begge. `ncp-se`
autentiserer seg med `private_key_jwt`, så den registreres gjennom `POST /clients` av jobben `register-clients`, siden
importerte klienter bare autentiserer seg med hemmeligheter. Passordene og hemmelighetene i `compose.yaml` er bare for
lokal bruk. Nøklene, signeringsnøklene til identitetsleverandøren og eID-stubben og nøkkelen til `ncp-se`, genereres i
`compose/` av `bin/generate-keys.sh`, og committes ikke.

Prosessene er native images, bygget med GraalVM. API-et tar lengst tid å bygge, minutter og rundt 12 GB minne, siden
den kjørbare filen har med FHIR-modellen og pakkene til validatoren. For å bygge ett image uten Compose, gi
`docker build` sin `Dockerfile`, fra roten av repositoriet:
`docker build -f modules/apps/portal/Dockerfile -t ncpeh-portal .`.

Imaget til identitetsleverandøren er det releasen av backend-prosjektet i `backend.version` publiserte, låst med digest
i `compose.yaml`, som `bin/generate-keys.sh` og `bin/configure-azure.sh` også leser, og som standardverdien av
`identityProviderImage` i `modules/tools/deploy/Pulumi.yaml` og i `Settings.kt` i deploy-modulen. Når du øker
`backend.version`, øk den på disse tre stedene, med digesten til indeksen som `docker buildx imagetools inspect
ghcr.io/the-backend-project/identity-provider-api:<version>` skriver ut. Det er bare bygget for `linux/amd64`, så på en
arm64-maskin, som en Mac med Apple Silicon, kjører Docker det under emulering.

CI bygger hvert image i en egen jobb, i quick build mode (`-Ob`), og en siste jobb kjører dem sammen og sjekker dem med
`bin/check-compose.sh`. Jar-ene er like byte for byte fra ett bygg til det neste, siden POM-en setter
`project.build.outputTimestamp`, så et image tas vare på i cachen til GitHub Actions under en hash av `Dockerfile`,
jar-ene og opsjonene til `native-image`, og bygges bare på nytt når en av dem endres.

## Testing

`mvn verify` tester mot en ekte SQL Server og en ekte Kafka-broker, ikke mot mocks av dem, og CI kjører det for hver
pull request, med de samme skriptene som starter dem lokalt. Testene går på flere nivåer:

| Hva | Tester |
|---|---|
| Hele forespørselen om et sammendrag, gjennom API-et, med stubbene av de nasjonale tjenestene og tokener testen utsteder selv: hele, delvise, avslåtte og ugyldige sammendrag, en tjeneste som feiler eller er for treg, en forespørsel som sendes på nytt, tokener uten DPoP, scope eller land, og utleveringen publisert til Kafka | `NcpehTest` |
| Leveringen av en utlevering til portalen over HTTP, med et tilgangstoken fra `private_key_jwt`, på nytt til portalen tar den | `NcpehPortalTest` |
| Sammenstillingen og omkodingen av sammendraget fra hver pasient i stubbene, og valideringen mot profilene i European Patient Summary, også av eksempelet til HL7 Europe | `AssemblerTest`, `SummaryValidatorTest`, `PackageValidationSupportTest` |
| Stubbene: pasientene, tjenestene som feiler eller svarer for sent, og innloggingen med eID-stubben med authorization code flow og PKCE, også over to instanser | `SourcesTest` |
| Behandlingsappen og innbyggerportalen: innlogging, sesjoner og utlogging, hvem som avvises, sanering av narrativene, og innsynsloggen, ført i rekkefølge og én gang for hver utlevering, fra Kafka, fra Kafka-triggeren i Azure Functions og over HTTP | `TreatmentTest`, `PagesTest`, `PortalTest`, `PortalFunctionsTest`, `PortalHttpTest` |
| Utrullingen til Azure, under Pulumis mocks: hva hver app får, nettverket, databasen og konfigurasjonen av stacken `demo` | `DeployTest`, `AppsTest`, `ConfigurationTest` |

To sjekker kjører hele kjeden, med de native imagene og identitetsleverandøren til backend-prosjektet:
`bin/check-compose.sh` i Compose, som CI kjører for hver pull request (se [Kjøring](#kjøring)), og
`bin/check-azure.sh` i stacken i Azure, som hver utrulling fra `release.yml` eller `deploy.yml` feiler uten (se [Utrulling av en
release](#utrulling-av-en-release)). Begge ber om et sammendrag som `ncp-se`, og ser utleveringen i pasientens
innsynslogg, på siden pasienten logger inn på med eID-stubben. `bin/check-compose.sh` logger også inn som lege i
behandlingsappen og slår opp et sammendrag.

## Arbeidsmåte

Arbeidet er delt i issues på [prosjektbrettet](https://github.com/orgs/the-backend-project/projects/1), og hver issue
løses i en gren og en pull request av sin egen, som lukker den. `main` tar bare imot endringer gjennom pull requests,
etter review, og når bygget og testene over har gått gjennom. README-en holdes i takt med koden i den samme pull
requesten, på norsk og engelsk. En pull request squash-merges, med tittelen sin, en Conventional Commit, som
commitens tittel, og gis ut og rulles ut hvis tittelen sier at den endrer det demoen kjører (se
[Utrulling av hver merget pull request](#utrulling-av-hver-merget-pull-request)), av workflows som sjekker at
utrullingen svarer.

## Utgivelser

En release publiserer imagene til prosessene til GitHub Container Registry, slik at en utrulling tar et image CI har
bygget for en kjent versjon i stedet for å bygge et. En release lages for hver merget pull request som endrer det
demoen kjører (se [Utrulling av hver merget pull request](#utrulling-av-hver-merget-pull-request)), eller av noen som
kan skrive til repositoriet, fra `main` når bygget av `main` har gått gjennom, ved å opprette en GitHub-release med
versjonen som tag, uten `v`. Workflowen `release.yml` publiserer så imagene med den gjenbrukbare workflowen `publish.yml` i
[the-backend-project/agents](https://github.com/the-backend-project/agents#publishing-a-release), som setter
versjonen til modulene til taggen, bygger jar-ene, og bygger hvert image for `linux/amd64`, uten quick build mode,
merket med repositoriet og versjonen, og pusher det med verktøyet i
[publish](https://github.com/the-backend-project/publish):

| Image | Bygget fra |
|---|---|
| `ghcr.io/the-backend-project/ncpeh-api:<version>` | `modules/apps/ncpeh/api` |
| `ghcr.io/the-backend-project/ncpeh-sources:<version>` | `modules/apps/sources` |
| `ghcr.io/the-backend-project/ncpeh-portal:<version>` | `modules/apps/portal` |
| `ghcr.io/the-backend-project/ncpeh-treatment:<version>` | `modules/apps/treatment` |

Imagene bygges parallelt, i én jobb hver, og sammendraget av releasens kjøring lister digesten til hvert image, som en
utrulling låser imaget den kjører med, siden en tag kan pushes på nytt. Når de fire imagene er publisert, ruller
`release.yml` ut releasen til Azure (se [Utrulling av en release](#utrulling-av-en-release)). En push som ghcr.io avviser, prøves på nytt opptil
tre ganger, 30, 60 og 90 sekunder senere, siden ghcr.io avviser den første pushen av en ny pakke mens den setter opp
pakken. Feiler et image likevel å bygge eller pushe, kjør de feilede jobbene i kjøringen på nytt, som bare bygger og
pusher sine images. En pakke på ghcr.io er privat når den pushes første gang, og
tokenet til workflowen kan ikke endre det, så etter den første releasen gjør en eier av organisasjonen hver av de fire
pakkene offentlige, under Package settings, Danger Zone, Change visibility, som for imagene til backend-prosjektet.

Identitetsleverandøren bygges ikke fra dette repositoriet: backend-prosjektet publiserer imaget med sine egne releaser
(se [The images of a release](https://the-backend-project.github.io/backend/deployment/#the-images-of-a-release)).

### Utrulling av hver merget pull request

En pull request som merges inn i `main`, gis ut og rulles ut hvis den endrer det demoen kjører, slik tittelen sier.
Pull requestene squash-merges med titlene sine som commitenes titler, som er
[Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/), som `fix: Log the disclosure of a summary that
is refused`, og workflowen [Check the title](.github/workflows/check-title.yml) sjekker tittelen til en pull request:

| Type | Gis ut og rulles ut | Versjon |
|---|---|---|
| `feat` | Ja | Neste minor-versjon |
| `fix`, `perf`, `revert` | Ja | Neste patch-versjon |
| `docs`, `test`, `ci`, `build`, `refactor`, `style`, `chore` | Nei | |
| En tittel uten en av typene | Nei, og kjøringen advarer om det | |

En brytende endring, merket med `!` etter typen, som i `feat!: ...`, øker minor-versjonen under 1.0.0, og
major-versjonen etter det. Når bygget av `main` går gjennom, lager workflowen
[`release-merged.yml`](.github/workflows/release-merged.yml) releasen på commiten, med den gjenbrukbare workflowen
`release-app.yml` i agents-repositoriet, hvis commitene siden forrige release krever det, og releasen starter
`release.yml`, som publiserer imagene og ruller dem ut. Slik gis to pull requester som merges etter hverandre, ut i
rekkefølge, og en `docs:`-pull request som merges etter en `fix:`, gir ut fiksen når bygget av `docs:`-commiten går
gjennom. Releasen lages med et token fra organisasjonens GitHub App, siden en som lages med workflowens eget token, ikke
ville starte `release.yml`, så repositoriet trenger variabelen `SYNC_APP_CLIENT_ID` og hemmeligheten
`SYNC_APP_PRIVATE_KEY`, som en eier av organisasjonen setter; se
[Deploying each merged pull request](https://github.com/the-backend-project/agents#deploying-each-merged-pull-request)
i agents-repositoriet.

## Utrulling til Azure

`modules/tools/deploy` er et [Pulumi](https://www.pulumi.com)-program som ruller ut demoen til Azure Functions, med
komponenten `FunctionsApp` i [deploy-azure](https://github.com/the-backend-project/deploy-azure): hver prosess, og
identitetsleverandøren, er en egen function app. Appene unntatt stubbene, som ikke tar vare på noe, deler én Azure
SQL-database, hver i sitt eget skjema, som de gjør lokalt, og egne function apper provisjonerer databasen til hver og
kjører migrate-adminprosessen dens. Function appene er integrert med ett virtuelt nettverk, der databasen har et privat
endepunkt. API-et leverer utleveringene til portalen over HTTP (se [Utleveringer](#utleveringer)), siden en Kafka-broker
ville kostet en fast pris. Med innstillingen `disclosures` satt til `kafka` går de i stedet gjennom [Event
Hubs](https://learn.microsoft.com/azure/event-hubs/azure-event-hubs-kafka-overview), som snakker Kafka: API-et
publiserer dem med Kafka-utboksen, som i Compose, og Functions-verten til portalen konsumerer dem med en Kafka-trigger.
Les README-en til deploy-azure for hva den ruller ut for hver app, og hvordan.

![Utrullingen til Azure](docs/images/deployment.svg)

Diagrammet er et UML-deploymentdiagram, der hver node har navnet til ressursen sin, selv om Azure legger et tilfeldig
suffiks til navnene på Key Vaultene. Hver app i Azure er en function app, og hver app med database har to til,
`-provision`, som provisjonerer databasen dens, og `-migrate`, som kjører migrate-adminprosessen dens, når maskinen som
ruller ut, kaller dem. Hver app, med Key Vaulten sin, som serveren til databasen og det virtuelle nettverket, ligger i
en egen ressursgruppe, som forklaringen nevner i stedet for å tegne den. Function appene, også stubbenes, er integrert
med subnettet `functions` i nettverket, og tegnet inni det, og all utgående trafikk fra dem går gjennom det. Serveren
til databasen har et privat endepunkt i subnettet `private-endpoints`, som en privat DNS-sone i nettverket oversetter
navnet til serveren til, slik [The virtual
network](https://github.com/the-backend-project/deploy-azure#the-virtual-network) i deploy-azure beskriver. Slik når
appene databasen i nettverket, og ingenting annet når den: serveren har ikke noe offentlig endepunkt, og
Entra-administratoren dens er en egen administrert identitet, som bare function appene som provisjonerer databasen, har.
Maskinen som ruller ut, kobler seg aldri til den. Resten er offentlig, slik deploy-azure lar det være: appene nås på de
offentlige URL-ene til function appene sine, også av hverandre, og Key Vaultene og lagringskontoene deres, og Event
Hubs-navnerommet, på de offentlige endepunktene sine. Med `disclosures` satt til `kafka` tar et Event Hubs-navnerom,
også i en egen ressursgruppe, plassen til veien fra API-et til portalen. Utelatt fra diagrammet: lagringskontoen,
managed identities, Application Insights og varslene til hver app, slik [What is
deployed](https://github.com/the-backend-project/deploy-azure#what-is-deployed) i deploy-azure beskriver; og Azure
Resource Manager, som maskinen som ruller ut, oppretter dem alle gjennom.

Dette går over HTTPS-veiene:

- Kontaktpunktet i et annet land får et token hos identitetsleverandøren, med DPoP, og spør API-et om sammendrag med
  det.
- Behandlingsappen logger inn leger hos identitetsleverandøren, som logger dem inn med eID-stubben. Den får et token som
  klienten `ncp-se`, med DPoP, og spør API-et om sammendrag med det.
- Nettleseren til pasienten logger inn på portalens side med innsynsloggen, gjennom identitetsleverandøren og
  eID-stubben, som diagrammet utelater, slik det utelater at legens nettleser går dit.
- API-et spør stubbene av de nasjonale tjenestene, henter nøklene til identitetsleverandøren, og får et token som
  `ncpeh-api`, for å levere utleveringene til portalen.
- Portalen logger inn pasienter hos identitetsleverandøren, som klienten `citizen-portal`, løser inn kodene deres, og
  henter nøklene dens. En innbyggerportal i et annet system ville slått opp en innsynslogg med et token for den samme
  klienten, med client credentials-granten.
- Maskinen som ruller ut, registrerer `ncp-se` og `ncpeh-api` hos identitetsleverandøren, med
  `compose/register-clients.sh`.

Veiene fra identitetsleverandøren til behandlingsappen og portalen er tegnet fordi den får URL-ene deres, men den
sender bare nettleseren videre dit, som redirect-URI-ene til klientene `treatment` og `citizen-portal`: den kobler seg
ikke til.

Diagrammet tegnes fra selve Pulumi-programmet, med
[`DeploymentDiagram`](https://github.com/the-backend-project/deploy-azure#the-deployment-diagram) i deploy-azure, så det
kan ikke skli fra det som rulles ut. `bin/draw-diagrams.sh` kjører modusen `diagram` i programmet, med konfigurasjonen
til stacken som er valgt i `modules/tools/deploy`, eller til stacken som er navngitt i `DEPLOY_STACK`, under Pulumis
mocks: det oppretter ingenting i Azure, og trenger ikke Docker, men det leser konfigurasjonen med
`pulumi config --show-secrets`, så det trenger secrets provideren til stacken, som `PULUMI_CONFIG_PASSPHRASE`.
Diagrammet over er av en stack med standardverdiene, som leverer utleveringene over HTTP. Nodene utenfor Azure er gitt i
`Deploy.kt`, og `DeployTest` sjekker at veiene deres når appene og databasen, og at appene når databasen på det
private endepunktet i nettverket. Ikonene er Microsofts [Azure architecture
icons](https://learn.microsoft.com/azure/architecture/icons/), der vilkårene tillater dem i arkitekturdiagrammer og
dokumentasjon. Tegn det på nytt etter å ha endret utrullingen.

| App | Skjema i databasen | Får URL-en til | Utleveringer |
|---|---|---|---|
| Stubbene | Ingen | Sin egen, som utsteder for eID-stubben | |
| Identitetsleverandøren | `identity_provider` | eID-stubben, som den logger inn leger og pasienter med, og behandlingsappen og innbyggerportalen, der den importerer klientene med redirect-URI-ene | |
| API-et | `ncpeh` | Identitetsleverandøren, de nasjonale tjenestene og innbyggerportalen | Leverer dem til portalen over HTTP som `ncpeh-api`, eller publiserer dem til Event Hubs med Kafka-utboksen |
| Behandlingsappen | `ncpeh_treatment` | Identitetsleverandøren og API-et | |
| Innbyggerportalen | `ncpeh_portal` | Identitetsleverandøren, og sin egen, der `/callback` er redirect-URI-en | Tar dem fra API-et, eller fra Functions-verten sin, som konsumerer dem fra Event Hubs med en Kafka-trigger |

URL-ene til appene lages før appene, slik at identitetsleverandøren og behandlingsappen, og portalen, kan få
hverandres. En app som
henter fra en annen når den starter, slik identitetsleverandøren henter discovery-dokumentet til eID-stubben, og de
andre nøklene til identitetsleverandøren, rulles ut etter den. Når identitetsleverandøren er rullet ut, registrerer
`compose/register-clients.sh` `ncp-se` hos den fra maskinen som ruller ut, som i Compose, og `ncpeh-api`, klienten til
API-et, som API-et rulles ut etter. Hver app med en database har en egen rolle, som migrate-adminprosessen gir tilgang
til skjemaet, som i Compose, og egne brukere, oppkalt etter appen. `AppsTest` sjekker hva hver app får, under Pulumis
mocks.

### Utrulling av en release

Hver release rulles ut til stacken `demo` av `release.yml` når imagene er publisert (se [Utgivelser](#utgivelser)),
og en tidligere release kan rulles ut på nytt for hånd med workflowen `deploy.yml`. Kjør den fra Actions-fanen, eller
med `gh workflow run deploy.yml`, eventuelt med `-f tag=<versjon>`. Uten tag ruller den ut den siste releasen. Begge
setter `release` til releasens tag, og tar imaget til identitetsleverandøren fra `compose.yaml` ved den taggen, det som
releasen av backend-prosjektet i `backend.version` publiserte. Så kaller de workflowen
[`deploy-azure.yml`](https://github.com/the-backend-project/agents/blob/main/.github/workflows/deploy-azure.yml) i
agents-repositoriet. Den logger inn i Azure med OpenID Connect og på ghcr.io, setter de to i stackens konfigurasjon, og
kjører `pulumi up`, der programmet finner releasens fire images på ghcr.io og låser dem med digest, slik en lokal
`pulumi up` gjør (se [Utrulling](#utrulling)). Den bygger også Pulumi-programmet fra commiten workflowen kjøres fra:
releasens tag for `release.yml`, og grenen, vanligvis `main`, for `deploy.yml`.
Til slutt kjører den `bin/check-azure.sh demo`, og utrullingen feiler hvis sjekken feiler. Sjekken ber om et
sammendrag som `ncp-se`, gjennom den utrullede identitetsleverandøren og API-et, og slår opp utleveringen i
innbyggerportalens tilgangslogg, og på siden dens, innlogget med eID-stubben som Ingrid Haugen, slik
`bin/check-compose.sh` gjør i Compose. Den prøver hvert steg på nytt i opptil 10
minutter, fordi appene skalerer til null og databasen pauser. Sammendraget av
kjøringen lister releasen og stackens outputs, URL-ene til appene.

Stackens konfigurasjon er sjekket inn, som `modules/tools/deploy/Pulumi.demo.yaml`: nøklene og hemmelighetene som
`bin/configure-azure.sh` lager, kryptert med en nøkkel i Key Vault, så ingenting hemmelig ligger i klartekst i
repositoriet. Releasen og imaget til identitetsleverandøren settes av hver kjøring og sjekkes ikke inn. Settes opp én gang, utenfor koden:

1. En Owner av Azure-subscriptionen kjører
   [`bin/bootstrap-github.sh`](https://github.com/the-backend-project/deploy-azure#deploying-from-github-actions) i
   deploy-azure for dette repositoriet og GitHub-miljøet `azure`. Det lager Pulumi-backenden i Azure Blob Storage,
   Key Vault-nøkkelen som krypterer stackens hemmeligheter, og en service principal som miljøet logger inn som med
   OpenID Connect. Det setter også miljøets variabler. Vurder påkrevde godkjennere på miljøet, siden en kjøring ruller
   ut med en gang. Skriptet registrerer bare ressursleverandørene det trenger selv, så registrer de andre først, de som
   [Requirements](https://github.com/the-backend-project/deploy-azure#requirements) i deploy-azure lister, og
   `Microsoft.AlertsManagement` (se
   [deploy-azure#51](https://github.com/the-backend-project/deploy-azure/issues/51)): uten `Microsoft.Network` får den
   første utrullingen tidsavbrudd når den lager nettverket.
2. Den som kjørte det, og som har tilgang til tilstanden og nøkkelen, lager stackens konfigurasjon med dem, logget inn
   med `az login`, etter `mvn package -DskipTests`, og sjekker den inn:

   ```shell
   export PULUMI_BACKEND_URL=<variabelen PULUMI_BACKEND_URL i miljøet azure>
   export PULUMI_SECRETS_PROVIDER=<variabelen PULUMI_SECRETS_PROVIDER i miljøet azure>
   pulumi login "$PULUMI_BACKEND_URL"
   bin/configure-azure.sh demo
   git add modules/tools/deploy/Pulumi.demo.yaml
   ```

   `gh variable list --env azure` lister variablene. Innstillinger fra tabellen nedenfor, som `alertEmails`, går i samme
   fil.
3. Etter den første releasen gjør en eier av organisasjonen de fire pakkene offentlige, slik
   [Utgivelser](#utgivelser) sier. Utrullingen kan finne og hente dem før det også, siden workflowen logger inn på
   ghcr.io med workflowens token.

### Utrulling

En egen stack rulles ut fra en maskin, med imagene fra en release eller dem bygget der. Kravene er de til deploy-azure:
Java, Maven, Docker, som puller imaget til deploy-azure for function appene som provisjonerer databasen, `curl`, som
kaller dem og migrate-function appene, Pulumi- og Azure-CLI-ene, og ressursleverandørene i
[kravene](https://github.com/the-backend-project/deploy-azure#requirements) der, Event Hubs bare med `disclosures` satt
til `kafka`, i en subscription og en [region](https://github.com/the-backend-project/deploy-azure#regions) der du kan
opprette Azure SQL-servere. Fra roten av repositoriet:

```shell
mvn package -DskipTests
bin/configure-azure.sh demo                       # en stack kalt demo i swedencentral, med nøkler og hemmeligheter
pulumi --cwd modules/tools/deploy --stack demo up
```

Dette ruller ut den siste releasen (se [Utgivelser](#utgivelser)): Pulumi-programmet finner den høyeste versjonen som
alle de fire imagene til prosessene har på `ghcr.io/the-backend-project`, og låser hvert image med digesten, siden en tag
kan pushes på nytt, med [`Release`](https://github.com/the-backend-project/deploy-azure#deploying-a-release) i
deploy-azure. Sett `release` for å rulle ut en annen, og `registry` til eieren av pakkene til en fork. Utrullingen
puller imagene for `linux/amd64`, også på en arm64-maskin. Imaget til identitetsleverandøren er det i `compose.yaml` (se
[Kjøring](#kjøring)). Å kjøre `pulumi up` på nytt etter en ny release ruller ut appene der imaget er endret, og
migrerer databasene deres. `bin/configure-azure.sh` lager det `bin/generate-keys.sh`
lager for Compose, signeringsnøklene til identitetsleverandøren og eID-stubben og nøklene til `ncp-se` og `ncpeh-api`,
og hemmelighetene: til bootstrap-klienten, til identitetsleverandøren hos eID-stubben, og til klientene `treatment` og
`citizen-portal`, som identitetsleverandøren importerer med BCrypt-hashene deres. De tas vare på i konfigurasjonen til
stacken, nøklene og hemmelighetene kryptert, og bare de som mangler, lages når det kjøres på nytt. Hver app får
hemmelighetene sine gjennom et eget Key Vault, som app settings refererer til. `ncp-se` og `ncpeh-api` registreres én
gang for hver database, så nye nøkler til dem i konfigurasjonen til stacken tas ikke i bruk: slett stacken for å endre
dem. En ny database, som når serveren erstattes, får dem registrert på nytt.

For å rulle ut imager bygget på maskinen i stedet, bygg dem før `pulumi up`:

```shell
bin/build-azure-images.sh demo
```

Det bygger imagene til de fire prosessene for `linux/amd64`, som Azure Functions kjører, med taggen `amd64`, og setter
dem i konfigurasjonen til stacken, som `apiImage`, `sourcesImage`, `portalImage` og `treatmentImage`, i stedet for
releasens. På en arm64-maskin, som en Mac med Apple Silicon, bygges de under emulering, noe som tar lang tid, særlig for
API-et: å bygge på en amd64-maskin unngår det. Et image som er satt i konfigurasjonen til stacken, lokalt eller i et
register, rulles ut som det er: fjern det med `pulumi config rm` for å rulle ut releasens igjen.

Logg så inn som lege i behandlingsappen, `pulumi --cwd modules/tools/deploy --stack demo stack output treatmentUrl`,
eller spør etter et sammendrag som `ncp-se`:

```shell
cd modules/tools/deploy
java -cp '../../apps/ncpeh/api/target/lib/*' ../../../bin/NcpClient.java summary \
  "$(pulumi stack output identityProviderUrl --stack demo)" "$(pulumi stack output apiUrl --stack demo)" ncp-se \
  "$(pulumi config get ncpClientKey --stack demo)" 14835840264
```

`pulumi destroy` sletter alt igjen. En stack som ble rullet ut før appene delte en database, med en hver, får den delte
ved neste `pulumi up`, som sletter de gamle databasene med dataene. En stack som ble rullet ut med et containerregister,
som kjørte migrate-adminprosessene i Container Instances, sletter det ved neste `pulumi up`, og flytter appene inn i
det virtuelle nettverket.

| Nøkkel | Standard | Beskrivelse |
|---|---|---|
| `release` | Den siste | Taggen til releasen der imagene til prosessene rulles ut, de av de fire innstillingene nedenfor som ikke er satt |
| `registry` | `the-backend-project` | Eieren av pakkene til releasen på ghcr.io |
| `apiImage`, `sourcesImage`, `portalImage`, `treatmentImage` | Releasens | Imagene til prosessene, for `linux/amd64`: lokale, slik `bin/build-azure-images.sh` bygger dem, eller i et register, som utrullingen puller dem fra. Som standard pakkene `ncpeh-api`, … i releasen, låst med digest. |
| `identityProviderImage` | Det i `compose.yaml` | Imaget til identitetsleverandøren, for `linux/amd64`, som standard det releasen av backend-prosjektet i `backend.version` publiserte, låst med digest |
| `apiInstanceMemory` | `4096` | Minne i MB for hver instans av API-et: 512, 2048 eller 4096. Validatoren holder FHIR-pakkene, noen hundre MB, i minnet, og en instans med mer minne har flere prosessorer. |
| `databaseAutoPauseDelay` | Azures, 60 | Minutter uten tilkoblinger før databasen pauser, minst 15, eller `-1` for aldri å pause. Ikke for en gratis database, der Azure låser forsinkelsen til 60 minutter: deploy-azure avviser stacken hvis den er satt sammen med `databaseUseFreeLimit`. |
| `databaseUseFreeLimit` | `true` | Om databasen bruker [gratistilbudet for Azure SQL Database](https://learn.microsoft.com/azure/azure-sql/database/free-offer), som en subscription har ti av. Bare en database som opprettes, kan gjøres gratis, så å endre det på en stack som er rullet ut, kan feile, eller gi en ny database. Se [Kostnader](#kostnader). |
| `databaseMaxSize` | `0` | Største størrelse på databasen i GB, som lagringen faktureres etter, eller `0` for Azures standard, 32 GB, som også er det meste en gratis database kan ha |
| `alertEmails` | `[]` | E-postadresser som varsles om varslene på hendelser med alvorlighetsgrad warning, error og critical |
| `alertFrequency` | `15` | Minutter mellom evalueringene av varslene, eller `0` for ingen varsler |
| `disclosures` | `http` | Hvordan utleveringene går fra API-et til portalen: `http`, levert av API-et, eller `kafka`, gjennom et Event Hubs-navnerom, som har en fast pris |
| `professionalOrganisation` | `Karolinska University Hospital (demo)` | Organisasjonen til legene i behandlingsappen |
| `deployerIp` | Slås opp | Offentlig IP-adresse til maskinen som ruller ut, den eneste som slippes gjennom til function appene som provisjonerer databasen og kjører migrate-adminprosessene |

Nøklene og hemmelighetene, som `bin/configure-azure.sh` setter, er beskrevet i `Pulumi.yaml`. Pulumi krever hver nøkkel som `Pulumi.yaml`
deklarerer uten standardverdi, før programmet kjøres, så en innstilling i tabellen uten standardverdi, som
`databaseAutoPauseDelay`, er ikke deklarert der. `ConfigurationTest` sjekker at `Pulumi.demo.yaml` setter hver nøkkel
`Pulumi.yaml` krever, noe testene under Pulumis mocks ikke gjør.

### Kostnader

Det meste skalerer til null: function appene koster bare mens de behandler forespørsler, og databasen er gratis,
innenfor den månedlige grensen i gratistilbudet. Det private endepunktet til databasen, og den private DNS-sonen i
nettverket, har en fast pris, og det har også, med `disclosures` satt til `kafka`, Event Hubs-navnerommet. Det virtuelle
nettverket og integrasjonen av function appene med det koster ingenting. Se
[limitations](https://github.com/the-backend-project/deploy-azure#limitations) i deploy-azure.

Hva det koster, anslått fra listeprisene for betaling etter bruk i `swedencentral` i desember 2026, i amerikanske
dollar, med standardverdiene i konfigurasjonen til stacken, ennå ikke sjekket mot en faktura:

| Hva | Plan eller nivå | Pris | Per måned |
|---|---|---|---|
| Azure Monitor-varsler, tre for hver function app, hvert 15. minutt | | | Noen få dollar |
| Azure SQL Database (`ncpeh-db`) | General Purpose service tier, serverless compute tier, Gen5 hardware | Gratis, innenfor grensen i gratistilbudet | $0 |
| Azure Functions (`ncpeh-idp`, `ncpeh-sources`, `ncpeh-api`, `ncpeh-treatment`, `ncpeh-portal`, og `ncpeh-idp-migrate`, `ncpeh-api-migrate`, `ncpeh-treatment-migrate`, `ncpeh-portal-migrate`) | Flex Consumption plan | $0.000026 per GB-sekund, utover de 100 000 gratis i måneden for en subscription | Vanligvis $0 |
| Azure Private Link, det private endepunktet til databasen i `ncpeh-network` | | $0.01 per time, og $0.01 per GB hver vei | $7.30 |
| Azure DNS, den private DNS-sonen `privatelink.database.windows.net` i `ncpeh-network` | | $0.50 per måned, og $0.40 per million oppslag | $0.50 |
| Azure Virtual Network (`ncpeh-network`), med integrasjonen av function appene | | Gratis | $0 |
| Azure Key Vault, Application Insights og Azure Storage, for hver function app, oppkalt etter den | Key Vaults: Standard tier. Lagringskontoer: Standard performance tier, locally redundant | | Øre, innenfor de 5 GB logger i måneden som er gratis |
| Azure Event Hubs (`ncpeh-events`), én throughput unit, med `disclosures` satt til `kafka` | Standard tier, det laveste med Kafka-endepunktet | $0.03 per time | $22 |

Navnene er de stacken gir ressursene, som Pulumi legger til et tilfeldig suffiks på i Azure. Bare appene med en
database har en migrate-function app, som kjører når stacken rulles ut.

Brukt eller ubrukt koster det rundt $8 til $11 i måneden, rundt $8 av det for det private endepunktet og den private
DNS-sonen, resten for varslene, og $22 mer med Event Hubs.

Gratistilbudet gir databasen 100 000 vCore-sekunder med beregning i måneden, 32 GB data og 32 GB sikkerhetskopier, og
nullstilles ved starten av hver kalendermåned. En database som er oppe, faktureres for minst en halv vCore, så
vCore-sekundene varer i rundt 55 timer oppetid. Den pauser 60 minutter etter siste tilkobling, noe Azure låser for en
gratis database, så en økt på en halvtime bruker rundt 90 minutter av den. Utrulling bruker også noe, siden
provisjoneringen og migrate-adminprosessene kobler seg til. Når vCore-sekundene er brukt opp, pauser databasen til neste
måned, og demoen med den, siden alle appene unntatt stubbene har tilstanden sin der. En subscription har ti gratis
databaser, og regionen til den første er regionen til alle. Gratistilbudet har ingen SLA, beholder sikkerhetskopiene i
sju dager, og kan bare gis til en database når den opprettes, så å endre `databaseUseFreeLimit` på en stack som er
rullet ut, kan feile, eller gi en ny database, uten dataene. Uten det koster databasen $0.29 i timen mens den er oppe,
for en halv vCore, opptil $210 i måneden hvis den aldri pauser, og opptil $4.40 i måneden for 32 GB lagring. Sjekk
[priskalkulatoren](https://azure.microsoft.com/pricing/calculator/) for gjeldende priser.

### Prøvd i Azure

`deploy.yml` har rullet ut release 0.1.4 til stacken `demo`, med utleveringene levert over HTTP, og `bin/check-azure.sh`
passerte i den. Identitetsleverandøren og API-et, i sine native images, svarte på et sammendrag til `ncp-se`, API-et
leverte utleveringen til portalen med et tilgangstoken fra identitetsleverandøren, og portalen viste den i innsynsloggen
og på siden sin. Det var den første utrullingen med deploy-azure 0.9, som gjorde serverens egen administrerte identitet
til Entra-administratoren dens: det erstattet serveren, og med den databasen, så dataene til stacken begynte på nytt.
Function appene som provisjonerer databasen til hver app, provisjonerte den, som serveradministratoren, på 2 til 4 s
hver, migrate-function appene migrerte skjemaene, og `ncp-se` og `ncpeh-api` ble registrert på nytt. To av de fire nye
function appene for provisjonering klarte ikke å ta imot pakkene sine først, siden lagringsrollene deres ikke hadde
trådt i kraft ennå (se [deploy-azure#55](https://github.com/the-backend-project/deploy-azure/issues/55)), og
kjøringen lyktes da den ble kjørt på nytt. Med 0.1.2 har en lege også logget inn i
behandlingsappen, gjennom identitetsleverandøren og eID-stubben, og slått opp et sammendrag, og migreringen til
identitetsleverandøren kjørte mens den pausede databasen våknet, noe som tok 52 s. Appene nådde databasen gjennom det
private endepunktet, Key Vault-referansene sine og de offentlige URL-ene til hverandre.

Etter at appene hadde vært uten forespørsler en stund, ba `bin/measure-azure-cold-start.sh` om sammendrag slik
kontaktpunktet i Sverige gjør, uten behandlingsappen. Med databasen oppe, etter 10 minutter, tok tokenet 3,5 s, og det
første sammendraget 8,9 s: omtrent 3 s gikk til at Flex Consumption startet en instans av API-et og Functions-verten
dens, 1 s til at API-et begynte å lytte, og 4,8 s til oppvarmingen av validatoren, som sammendraget ventet på (se
[Begrensninger](#begrensninger)). Med databasen pauset ventet identitetsleverandøren omtrent 50 s på at den våknet, og
det første sammendraget tok deretter 10–14 s, noe en klient med kortere tidsavbrudd gir opp før. Senere sammendrag tok
0,5–0,9 s. Instansen av API-et brukte, med Functions-verten, omtrent 1 GB av de 4096 MB i `apiInstanceMemory`. En gratis
database pauser etter 60 minutter uten tilkoblinger; uten gratistilbudet holder `databaseAutoPauseDelay` satt til `-1`
databasen i gang, til prisen for beregningen. [#82](https://github.com/the-backend-project/ncpeh-demo/issues/82) handler
om å korte ned kaldstarten, og å bygge den oppvarmede validatoren inn i native imaget, neste steg i
[#44](https://github.com/the-backend-project/ncpeh-demo/issues/44), ville tatt oppvarmingen ut av den.

Behandlingsappen og portalen starter uten å vente på databasen, og en tråd kobler seg til den til den svarer, noe som
vekker den. Venter de fortsatt på den når de begynner å lytte, etter 3 s, svarer de sidene en nettleser ber om med 503
og en side som sier at systemet starter opp igjen, med anslagsvis hvor mange sekunder som gjenstår av et minutt, og
som laster seg selv på nytt hvert 5. sekund, uten skript. Siden er en inboksforespørsel som ikke lagres, på en
entitetstype som ikke lagres, så tilstandsmaskinen svarer den uten databasen. Andre forespørsler venter på en
tilkobling, i 2 s til databasen har svart. Dette er ennå ikke prøvd i Azure.

## Begrensninger

- **Ikke MyHealth@EU slik det er i drift i dag.** Se [MyHealth@EU i dag](#myhealtheu-i-dag).
- **De nasjonale tjenestene er stubber**, med en håndfull oppdiktede pasienter, og eID-en er også en stubb: én, for
  helsepersonellet i behandlingslandet og innbyggerne i Norge, fordi identitetsleverandøren har én oppstrøms
  leverandør, der hvert land ville hatt sin egen eID. Siden stubben ikke husker noen kode, kan en kode løses inn mer
  enn én gang innen de 60 sekundene den varer, noe en ekte eID må avvise.
- **Omkodingen** mapper bare de få ICPC-2-kodene til pasientene i demoen, fra en tabell i koden i stedet for en
  terminologiserver.
- **Et sammendrag rett etter starten er tregere**: validatoren varmes opp etter at API-et har begynt å lytte, omtrent
  halvparten av det til at HAPI FHIR parser alle definisjonene i FHIR R4 selv for å finne typene. I Compose, i native
  imaget en release bygger, lytter API-et etter omtrent et sekund, og oppvarmingen tar 2,4–3,0 s, med 1 CPU som med 12,
  siden den kjører på én tråd, og omtrent 5,5 s med 512 MB, der den har for lite minne. På JVM-en tar den 3–4 s. Et
  sammendrag som etterspørres så snart API-et svarer på `/health`, venter på det som gjenstår å parse, og besvares når
  oppvarmingen er ferdig, etter 2,7–5,4 s, eller 8 s med 1 CPU og 512 MB. Når API-et er varmt, tar et sammendrag
  0,2–1,1 s, det første som de senere, og API-et bruker omtrent 550 MB. Dette betyr noe der API-et startes ved behov,
  som i Azure Functions, der oppvarmingen tok 4,3–4,8 s, og det første sammendraget etter en kaldstart 9–14 s (se
  [Prøvd i Azure](#prøvd-i-azure)).
- **Prosedyrer og medisinsk utstyr** er alltid utilgjengelige, siden det ikke finnes noen kilde for dem.
- **Ingen oversettelse**: narrativene og visningstekstene er på engelsk, og språket i mottakerlandet etterspørres ikke.

[helseid]: https://utviklerportal.nhn.no/informasjonstjenester/helseid/protokoller-og-sikkerhetsprofil/sikkerhetsprofil/docs/sikkerhetskrav_enmd
