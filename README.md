# aap-unntaksvurdering-11-12

Backend for unntaksvurdering etter folketrygdloven § 11-12 for brukere som har arbeidsavklaringspenger (AAP) i Arena.
Veileder vurderer saken, og beslutter i Nav arbeid og ytelser godkjenner eller sender den tilbake.

Appen kjører i GCP på Nais, med egen Postgres-database. Frontend ligger i
[aap-saksbehandling](https://github.com/navikt/aap-saksbehandling) og kaller appen med saksbehandlers OBO-token.

## Slik virker det

1. En trigger oppretter en behandling på en arenasak med M2M-token. Appen henter personen fra
   [aap-arenaoppslag](https://github.com/navikt/aap-arenaoppslag) og lagrer relevansvurdering `JA` automatisk.
2. Veileder (rollen `SAKSBEHANDLER_OPPFOLGING`) vurderer om 11-12 er relevant og vurderer deretter vilkårene.
   Svarer veileder nei på relevans, går saken rett til beslutter.
3. Beslutter (rollen `BESLUTTER`) godkjenner eller sender tilbake med kommentar. Beslutter kan ikke beslutte
   vurderinger hen har gjort selv.

En arenasak kan ha flere behandlinger, men bare én som ikke er besluttet. Vurderinger blir aldri slettet eller endret:
en ny vurdering erstatter den forrige, og historikken ligger i databasen.

Ikke bygd ennå: oppgaver i oppgavekø, arkivering i Joark, vedtak i Arena og brevbestilling.

## API

Alle endepunkter krever Entra ID-token og svarer med JSON.

| Endepunkt | Token | Beskrivelse |
|---|---|---|
| `POST /api/11-12/{saksnummer}/opprett` | M2M fra trigger | Oppretter behandling, eller gir den åpne som finnes |
| `GET /api/11-12/{saksnummer}` | Saksbehandler | Personen og alle behandlinger på arenasaken |
| `GET /api/11-12/{saksnummer}/{behandlingId}` | Saksbehandler | Behandlingen med status og hva innlogget bruker kan gjøre |
| `GET`/`POST .../{behandlingId}/relevans` | Saksbehandler | Skjema 1: er 11-12 relevant |
| `GET`/`POST .../{behandlingId}/vilkar` | Saksbehandler | Skjema 2: vilkårene i 11-12 |
| `POST .../{behandlingId}/beslutt` | Saksbehandler | `GODKJENT` eller `SENDT_TILBAKE` med kommentar |

`{saksnummer}` er arenasaksnummeret på formatet `år-løpenummer`, for eksempel `2024-123`. Alle saksbehandlerkall
sjekker tilgang til personen hos [aap-tilgang](https://github.com/navikt/aap-tilgang).

I dev kan du lage token med azure-token-generator:
[M2M-token](https://azure-token-generator.intern.dev.nav.no/api/m2m?aud=dev-gcp:aap:unntaksvurdering) og
[OBO-token](https://azure-token-generator.intern.dev.nav.no/api/obo?aud=dev-gcp:aap:unntaksvurdering).

## Integrasjoner

| Tjeneste | Brukes til | Token |
|---|---|---|
| aap-tilgang | Tilgang til person og roller | OBO |
| aap-arenaoppslag | Personen på arenasaken | M2M ved opprettelse, ellers OBO |
| PDL | Navn og alle identer til personen | M2M |
| NOM | Navn og enhet til veileder og beslutter | M2M |
| Norg2 | Navnet på enheten | Ingen |

## Lokalt utviklingsmiljø

Du trenger JDK 25 og Docker. Testene og `TestApp` starter Postgres med Testcontainers.

For macOS og Linux anbefaler vi Colima. Det kan være nødvendig med disse innstillingene:

- `export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=$HOME/.colima/docker.sock`
- `export DOCKER_HOST=unix://$TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`
- `export TESTCONTAINERS_RYUK_DISABLED=true`

### Tester

```bash
./gradlew :app:test
```

### Kjøre lokalt

`TestApp` kjører appen på http://localhost:8089 med fakes for aap-tilgang, PDL, NOM, Norg2 og Texas. Den skriver ut
token for veileder (`Z999999`) og beslutter (`Z888888`) ved oppstart, og oppretter tre testsaker:

| Sak | Status |
|---|---|
| `2024-101` | `ÅPEN` |
| `2024-102` | `TIL_BESLUTNING` |
| `2024-103` | `SENDT_TILBAKE` |

Run-konfigurasjonene for IntelliJ ligger i `.run/`:

- **TestApp (med testcontainers):** databasen nullstilles ved hver omstart.
- **TestApp (med docker-compose):** starter `docker-compose up postgres` først og beholder data mellom omstarter.
- **TestApp (mot lokal arenaoppslag):** bruker aap-arenaoppslag sin TestApp på http://localhost:8087 i stedet for fake.

Uten IntelliJ:

```bash
./gradlew :app:runTestApp
```

Ny sak uten token, som triggeren ellers oppretter:

```bash
curl -XPOST localhost:8089/dev/11-12/2024-200/opprett
```

Kjører du [aap-saksbehandling](https://github.com/navikt/aap-saksbehandling) lokalt, kan du bytte mellom veileder og
beslutter med «Bytt bruker». Rollene følger gruppene i det lokale tokenet.

### Opprette behandling i dev

Skriptet henter M2M-token fra azure-token-generator og kaller `/opprett`, slik triggeren gjør. Krever naisdevice, og
saken må finnes i arenaoppslag i dev:

```bash
./scripts/opprett-dev-behandling.sh 2024-101
```

## Deploy

`release.yml` kjører ved push til `main` og kan også startes manuelt fra GitHub Actions. Den deployer til dev-gcp.
Deploy til prod er ikke slått på ennå.

## Henvendelser

Spørsmål knyttet til koden eller repoet kan stilles som issues her på GitHub.

### For Nav-ansatte

Interne henvendelser kan sendes via Slack i kanalen
[`#ytelse-app-værsågod`](https://nav-it.slack.com/archives/C0312J501GX).
