# aap-unntaksvurdering – instruksjoner for KI-agenter

Enkel Ktor-backend for unntaksvurdering etter folketrygdloven § 11-12 (AAP). Kjører i GCP på Nais (dev-gcp og
prod-gcp) med egen Postgres-database. Kalles fra `aap-saksbehandling` med saksbehandlers OBO-token.

**Dette er ikke behandlingsflyt eller postmottak.** Appen har ingen motor, ingen flyt, ingen steg, ingen
avklaringsbehov og ingen `RepositoryRegistry`/`GatewayProvider`. Den eneste jobben er den nattlige i `jobb/`, som er
en coroutine og ikke bruker `motor`. Ikke innfør Kelvin-biblioteker som
`motor`, `dbconnect` eller `dbmigrering`. Kopierer du mønstre fra de appene, ta bare med selve ideen (grunnlag,
vurdering, fakes) og tilpass den til den enkle strukturen her.

Detaljert veiledning ligger som skills i `.agents/skills/`:

| Skill | Bruk når |
|---|---|
| `ny-vurdering` | Ny grunnlags- eller vurderingstype: migrasjon, domene, repository, service, endepunkt og test |
| `testing` | Du skal skrive, endre eller kjøre tester |
| `git-workflow` | Du skal committe, lage branch eller pull request |

## Teknologi

| Område | Valg |
|---|---|
| Språk | Kotlin 2.4, JVM 25 |
| Server | Ktor (Netty) |
| Database | Postgres i Nais (`gcp.sqlInstances`), HikariCP, rå JDBC |
| Migrasjoner | Flyway, `app/src/main/resources/db/migration/` |
| Autentisering | Entra ID via Texas (`authentication(ENTRA_ID)` fra Kelvin `server`) |
| Tilgangskontroll | aap-tilgang `POST /tilgang/person` (bare Tilgangsmaskinen) |
| HTTP-klient | Ktor CIO, felles oppsett i `HttpKlient.lag()` |
| Tester | `kotlin.test`, AssertJ, Ktor `testApplication`, Postgres med Testcontainers |

Versjoner står i `gradle/libs.versions.toml`. Felles Gradle-oppsett ligger i
`build-logic/src/main/kotlin/aap.conventions.gradle.kts`.

## Struktur

```
app/src/main/kotlin/no/nav/aap/unntaksvurdering/
  App.kt                 Oppstart og komposisjonsrot: plugins, auth, ruter
  AppConfig.kt           Konfigurasjon (DB_JDBC_URL, shutdown-tider)
  Felles.kt              Metrics, actuator, JSON-mapper, HttpKlient, Personident
  plugins/StatusPages.kt Feilhåndtering til HTTP-svar
  database/Database.kt   DataSource, Flyway og transaksjon { }
  tilgang/               TilgangGateway (aap-tilgang) og medTilgangTilPerson
  arenaoppslag/          Gateway og rute mot aap-arenaoppslag
  pdl/                   PdlGateway: alle folkeregisteridenter til en person
  ansatt/                AnsattInfoGateway: navn (NOM) og enhet (Norg2) for vurdert av og besluttet av
  oppgave/               OppgaveGateway: sender statusendringer til aap-oppgave
  jobb/                  Nattlig jobb som oppretter behandlinger for kandidatene fra arenaoppslag, og LederGateway
  vurdering1112/         behandlingen av 11-12: domene, repository, service, alle /api/11-12-ruter
  relevans/              Skjema 1: grunnlag og vurdering for om 11-12 er relevant
  vilkar/                Skjema 2: grunnlag og vurdering for vilkårene i 11-12
.nais/                   dev.yaml og prod.yaml, ett komplett manifest per miljø
.github/workflows/       pr.yml, release.yml (aap-workflows)
```

Nytt skjema får en egen pakke med repository (`relevans/` er malen). Ruter og service for behandlingen ligger i
`vurdering1112/`. `App.kt` kobler sammen. Det finnes ingen dependency injection; send avhengigheter inn i
konstruktøren.

## Domenet

### Begreper

- **Sak:** en arenasak, identifisert med arenasaksnummer (`år-løpenummer`). Saken følger brukeren og lever i
  Arena. Vi oppretter, endrer og eier aldri saker.
- **Behandling:** behandlingen av en 11-12-vurdering på en sak, altså oppgaven veileder og beslutter jobber med.
  Den ligger i tabellen `behandling_11_12` og typen `Behandling1112`, og identifiseres med `behandlingId` (UUID), som også er primærnøkkel og fremmednøkkel i grunnlags- og beslutningstabellene.
- **Vurdering:** svaret på ett skjema i en behandling (relevans eller vilkår). Se `ny-vurdering`.

Bruk «sak» bare om arenasaken og «behandling» om det vi behandler her. Det gjelder i kode, meldinger, tester og
dokumentasjon.

### Regler

- **Behandling** (`behandling_11_12`): knyttet til en sak med arenasaksnummer.
  Tilsvarer en behandling i behandlingsflyt og identifiseres utad med `behandlingId` (UUID). En sak kan ha
  flere, men **bare én som ikke er `BESLUTTET` eller `AVSLUTTET`** (partiell unik indeks i databasen).
  Opprettes av den nattlige jobben (se under), eller av en ekstern trigger med M2M-token
  (`POST /api/11-12/{saksnummer}/opprett`). Finnes en åpen
  behandling, svarer vi 200 med den. Nye vilkår for opprettelse legges i `Vurdering1112Service.sjekkKanOpprette`.
  Personident hentes fra arenaoppslag ved opprettelse, lagres på behandlingen og brukes i all tilgangskontroll.
- **Arenasaksnummer og behandlingId er nøkkelen** i endepunktene: `GET /api/11-12/{saksnummer}` lister
  behandlingene, resten ligger under `/api/11-12/{saksnummer}/{behandlingId}/...`. Ingen av dem er
  personidentifikatorer, så de kan stå i URL.
- **Grunnlag og vurdering:** hvert skjema har en vurderingstabell og en grunnlagstabell. Grunnlaget peker på
  gjeldende vurdering med `aktiv = true`. Se skillen `ny-vurdering`.
- **Vurderinger slettes eller endres aldri.** Ny vurdering: forrige grunnlag får `aktiv = false`, og ny vurdering og
  nytt aktivt grunnlag settes inn i samme transaksjon. Eneste unntak er at `besluttet_av`/`besluttet_tid` settes
  én gang.
- **Status og regler** (håndheves i `Vurdering1112Service`, som låser behandlingsraden med `FOR UPDATE` før sjekken):

  | Status | Hos | Vurderinger kan endres | Kan besluttes |
  |---|---|---|---|
  | `ÅPEN` | veileder | ja | nei |
  | `TIL_BESLUTNING` | beslutter | nei (409) | ja |
  | `SENDT_TILBAKE` | veileder | ja | nei (409) |
  | `BESLUTTET` | ingen | nei (409) | nei (409) |
  | `AVSLUTTET` | ingen | nei (409) | nei (409) |

  Lagret vilkårsvurdering sender behandlingen til beslutter (`TIL_BESLUTNING`), også etter tilbakesending. Lagret relevans
  som ikke er `JA` (`Relevans1112.erRelevant`) gir `AVSLUTTET`, også etter tilbakesending: vilkårene vurderes ikke,
  og behandlingen går ikke til beslutter (ingen rad i `beslutning`). En tidligere vilkårsvurdering gjøres inaktiv.
  `BESLUTTET` og `AVSLUTTET` er avsluttede behandlinger (`erAvsluttet`), og saken kan da få en ny behandling.
- **Vurdering:** `POST` på skjemaene krever rollen `SAKSBEHANDLER_OPPFOLGING` (veileder på Nav-kontoret, hentet fra
  aap-tilgang `/roller`). Uten rollen svarer vi 403.
- **Beslutning:** `POST /api/11-12/{saksnummer}/{behandlingId}/beslutt` med `utfall` `GODKJENT` eller `SENDT_TILBAKE`.
  Tilbakesending krever kommentar. Som `FATTE_VEDTAK` i behandlingsflyt: krever rollen `BESLUTTER` (NAY, hentet fra
  aap-tilgang `/roller`), og beslutter kan ikke ha gjort noen av de aktive vurderingene selv (fire øyne).
  Beslutningene lagres i `beslutning`-tabellen, som bare får nye rader.
- **Frontend utleder visning fra `GET /api/11-12/{saksnummer}/{behandlingId}`:** `handlinger.kanVurdere` og
  `handlinger.kanBeslutte` er regnet ut for innlogget bruker ut fra status, rolle og fire øyne. Begge `false` betyr skrivebeskyttet visning.
  `tilbakesending` har beslutters kommentar når status er `SENDT_TILBAKE`. Legg nye regler i servicen og i
  `Handlinger`, ikke i frontend.
- **Person i behandlingen:** `GET /api/11-12/{saksnummer}` og `GET /api/11-12/{saksnummer}/{behandlingId}` har `person`
  med fødselsnummer (lagret ved opprettelse, i oversikten fra nyeste behandling) og navn
  (fra PDL ved hvert oppslag, cachet i 15 minutter). Bare etter tilgangssjekk, aldri i svaret til triggeren.
- **Vurdert av og besluttet av** i `sporing` har `ident`, `dato`, `ansattnavn` og `enhetsnavn`. Navn og enhet
  slås opp ved hvert kall (cachet i én time) og er `null` når oppslaget feiler, eller når vurderingen er gjort av Kelvin.
- **Automatiske vurderinger** lagres med `vurdert_av = VurdertAv.KELVIN`. Skjema 1 får `JA` automatisk ved
  opprettelse.
- **Oppgaver:** hver statusendring (opprettelse, til beslutter, sendt tilbake, besluttet, avsluttet) sendes som
  `Vurdering1112OppdatertHendelse` til aap-oppgave (`POST /oppdater-arena-1112-oppgaver`, M2M-token med app-rollen
  `oppdater-arena-1112-oppgaver`). `Vurdering1112Service.oppdaterOppgave` kalles som siste steg i transaksjonen som
  lagrer, mens behandlingen er låst. Kallet har 3 sekunders tidsavbrudd, så en treg aap-oppgave ikke holder alle
  connections. Feiler kallet, rulles endringen tilbake og klienten får 503. Kontrakten er
  kopiert inn i `oppgave/` til aap-oppgave publiserer den. Ny status hos oss må legges til i
  `Vurdering1112Oppgavestatus` og i kontrakten i aap-oppgave. Transaksjonell outbox kan erstatte det synkrone kallet
  senere.
- **Ikke bygd ennå** (se flyten i teamets skisse): arkivering i Joark, vedtak i Arena og brevbestilling.

### Nattlig jobb

`jobb/OpprettKandidaterJobb` kjører kl. 03:00 norsk tid og oppretter behandlinger for kandidatene fra arenaoppslag
(`GET /api/v1/unntaksvurderingskandidater`, M2M-token).

- **Bare i dev inntil videre.** `server()` starter jobben bare når `Miljø.erDev()` (`NAIS_CLUSTER_NAME` er
  `dev-*`). Ellers, også lokalt og i tester, startes den ikke. I dev kan den kjøres manuelt med
  `POST /api/dev/jobb/opprett-kandidater` og M2M-token fra en app i `TILLATTE_TRIGGERE` (azure-token-generator).
  Den manuelle kjøringen spør ikke elector og prøver ikke igjen. Endepunktet finnes ikke i prod.
- **Bare lederen kjører den.** `leaderElection: true` i manifestene. `NaisLederGateway` spør elector
  (`ELECTOR_GET_URL`) rett før hver kjøring, fordi lederen kan bytte etter oppstart.
- **Én behandling per vedtak.** Behandlingen lagrer gjeldende vedtak (`arena_vedtak_id`). Saken får ikke ny
  behandling for samme vedtak, heller ikke når den forrige er avsluttet (`OpprettResultat.VedtaketErBehandlet`).
  Uten dette ville saken fått ny behandling hver natt til Arena har vedtak for neste periode. Behandlinger fra
  triggeren har ikke vedtak.
- **Nye forsøk.** Feiler en kandidat, eller feiler kallet til elector eller arenaoppslag, prøver jobben igjen
  hver time opptil 3 ganger, deretter neste natt. Det er trygt fordi vedtaket hindrer duplikater.
- **Varsling.** Feilet kandidat med frist innen 3 dager logges som `ERROR` ved hvert forsøk. Når jobben gir opp,
  telles de som fortsatt feiler, i `unntaksvurdering_kandidat_frist_naer_feilet_total`. Feil som går over ved et nytt
  forsøk, gir altså ikke varsel. `unntaksvurdering_kandidat_total{utfall}` teller forsøk, ikke kandidater.
  `unntaksvurdering_jobb_siste_vellykkede_kjoring_seconds`
  er tidspunktet for siste kjøring uten feil, bare satt på lederen. Den er 0 etter omstart til neste vellykkede kjøring.
- Tapte kjøringer (ingen pod kl. 03:00) tas ikke igjen; kandidaten står i lista til fristen er passert.

## Kommandoer

```bash
./gradlew :app:test                                        # alle tester, krever Docker (Testcontainers)
./gradlew :app:test --tests 'no.nav.aap.unntaksvurdering.AppTest'
./gradlew :app:compileKotlin                               # rask kompileringssjekk
./gradlew build                                            # bygger også app-all.jar for Dockerfile
./gradlew :app:runTestApp                                  # lokal app på :8089 med fakes, Postgres via Testcontainers
docker-compose up -d postgres                              # alternativ: varig Postgres på localhost:5440
DB_JDBC_URL='jdbc:postgresql://localhost:5440/postgres?user=postgres' ./gradlew :app:runTestApp
```

`TestApp` (`app/src/test/kotlin/.../TestApp.kt`) bruker alltid fakes for aap-tilgang, PDL, NOM/Norg2 og Texas, og skriver ut
et lokalt token ved oppstart. arenaoppslag er fake med mindre `INTEGRASJON_ARENAOPPSLAG_URL` er satt
(f.eks. `http://localhost:8087` for arenaoppslag sin TestApp); da brukes den ekte gatewayen, og saksbehandlers
token sendes videre uendret. På samme måte er oppgave fake (logger hendelsene) med mindre `INTEGRASJON_OPPGAVE_URL`
er satt (f.eks. `http://localhost:8084` for oppgave sin TestApp); da sendes et lokalt M2M-token med app-rollen, og
TestApp stopper med en tydelig feil hvis oppgave ikke svarer når testbehandlingene opprettes.
Er `DB_JDBC_URL` satt, brukes den databasen; ellers startes Postgres med
Testcontainers. IntelliJ-konfigurasjonene ligger i `.run/`: `TestApp (med testcontainers)`,
`TestApp (med docker-compose)`, `TestApp (mot lokal arenaoppslag)` og `TestApp (mot lokal oppgave)`. Docker-compose-varianten starter
`docker-compose up postgres` først. Alle krever Docker.

Bare i `TestApp`, aldri i prod (koden ligger i testkildene):
- **Testbehandlinger** opprettes ved oppstart hvis de ikke finnes: `2024-101` (`ÅPEN`), `2024-102` (`TIL_BESLUTNING`) og
  `2024-103` (`SENDT_TILBAKE`). Veileder er `Z999999` og beslutter `Z888888`, som tokenene som skrives ut.
- **Dev-endepunkt** uten token: `POST localhost:8089/dev/11-12/{saksnummer}/opprett` oppretter en ny behandling, som triggeren ellers gjør.
  `POST localhost:8089/dev/11-12/jobb/opprett-kandidater` kjører den nattlige jobben én gang mot fake-kandidatene
  (`2024-201`, `2024-202` og testbehandlingen `2024-101`, som hoppes over).
- Legg ikke testdata i `app/src/main`. Dev-endepunkter hører hjemme i `TestApp`. Unntaket er
  `/api/dev/jobb/opprett-kandidater` (se Nattlig jobb), som bare registreres når `Miljø.erDev()` og krever token.

## Kjerneregler

- **Lagdeling:** rute → service → repository. Ruter validerer input, sjekker tilgang og mapper til DTO.
  Servicen åpner transaksjonen. Repositoryet får en `Connection` og kjører SQL, ingenting annet.
- **Transaksjoner:** bruk `database.transaksjon { con -> ... }`. Den committer når blokken fullfører og ruller
  tilbake ved exception. Flere repository-kall i samme blokk deler transaksjon. Ikke åpne connections på andre måter.
- **SQL:** rå JDBC med `PreparedStatement` og `?`-parametere. Aldri bygg SQL med strengkonkatenering av input.
  Ingen ORM.
- **Migrasjoner:** én ny fil per endring, `V<n>__beskrivelse.sql`. Endre aldri en migrasjon som er deployet.
- **Tilgang:** alle `/api/11-12`-ruter for saksbehandlere går gjennom `medTilgangTilBehandling`, trigger-ruter gjennom
  `medTilgangForTrigger`, og ruter med personident i body gjennom `medTilgangTilPerson`. Saksbehandlerrutene avviser
  M2M-token og spør aap-tilgang med saksbehandlers token. Ikke hopp over dem, heller ikke for lesing.
- **Personidentifikator** (fødselsnummer, d-nummer) skal aldri stå i URL. Bruk `POST` med identen i JSON-body.
- **Identer kan endre seg.** En person kan bytte fødselsnummer (f.eks. fra d-nummer). Derfor:
  - Lagring: bruk identen saksbehandler oppga.
  - Oppslag i egen database: hent alle identer med `PdlGateway.hentAlleIdenter` og søk med alle
    (`WHERE personident = ANY (?)`). Kall PDL før transaksjonen åpnes.
  - Kall til andre tjenester: tar endepunktet én ident, send den oppgitte. Tar det en liste, send alle.
  - Tilgangssjekk mot aap-tilgang gjøres med den oppgitte identen.
- **Logging:** aldri logg fødselsnummer, navn, token eller request-body. `Personident.toString()` er maskert med vilje.
- **Domeneobjekter returneres ikke direkte.** Map til en DTO i rutefilen.
- **Alle svar fra `/api` og `/dev` er JSON,** også feil og `POST`. Frontend forventer det. Feil sendes med
  `call.svarFeil(status, melding)` (`{"melding": ...}`), aldri `call.respond(HttpStatusCode.X)` uten body. Lagring
  svarer med oppdatert grunnlag, beslutning med behandlingen. 401, 404 og 405 som Ktor lager selv, gjøres om til JSON i
  `plugins/StatusPages.kt`. Bare `/actuator/*` svarer med tekst.
- **Utgående kall:** lag en gateway med et grensesnitt (`XxxGateway`) og en impl (`XxxGatewayImpl`). Bruk
  `AzureOBOTokenProvider` når saksbehandler er kjent, `AzureM2MTokenProvider` bare for kall uten bruker. Unntak: PDL
  kalles med M2M, fordi OBO mot PDL krever egne AD-roller og tilgangen allerede er sjekket. Legg URL og
  scope i både `.nais/dev.yaml` og `.nais/prod.yaml` som `INTEGRASJON_XXX_URL`/`INTEGRASJON_XXX_SCOPE`, og les dem med `requiredConfigForKey`.
  Husk `accessPolicy.outbound` her og inbound-regel i appen du kaller.

## Språk og navngiving

- Norsk bokmål i identifikatorer, kommentarer, loggmeldinger og testnavn. Bruk æ, ø og å, ikke `ae`/`oe`/`aa`.
- Skriv kommentarer bare når koden ikke forklarer seg selv, og forklar *hvorfor*.
- Kotlin official style, 4 mellomrom, ingen star imports.

## Etter kodeendringer

Kjør `./gradlew :app:test` og rett alle feil før du sier at oppgaven er ferdig. Gjelder også små endringer.

Vi vil bare ha tester som gir verdi over tid: de skal sikre mot regresjonsfeil eller dokumentere oppførselen til
koden for andre utviklere. Tester som bare var nyttige under utviklingen, kan slettes når koden er ferdig. Se
skillen `testing`.

## Git

Strenge regler, detaljer i skillen `git-workflow`:

- Aldri commit uten at brukeren har godkjent både endringene og commit-meldingen.
- Aldri push. Aldri commit på `main`.
- Ikke lag pull requests; foreslå tittel og beskrivelse.

## Ikke gjør dette

- Ikke legg til motor, flyt, steg, avklaringsbehov, jobber eller Kafka uten at brukeren ber om det.
- Ikke legg agentfiler i `.claude/`, `.opencode/`, `.pi/` eller `.github/copilot-instructions.md`.
  Alt ligger i `AGENTS.md` og `.agents/`.
- Ikke kall eksterne tjenester med M2M-token når du har saksbehandlers token tilgjengelig.
