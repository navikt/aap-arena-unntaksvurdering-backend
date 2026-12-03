---
name: testing
description: Hvordan skrive og kjøre tester i aap-unntaksvurdering - Ktor testApplication med H2 i PostgreSQL-modus, fakes for TilgangGateway og ArenaoppslagGateway, mock av Texas-introspeksjon og testtokens. Bruk før du skriver, endrer, kjører eller feilsøker en test.
---

# Testing

## Prinsipper

0. **Bare tester som gir verdi over tid.** En test skal oppfylle minst ett av disse kriteriene:
   1. Den sikrer oss mot regresjonsfeil.
   2. Den dokumenterer hvordan koden oppfører seg, slik at andre utviklere forstår den bedre.

   Tester som bare hjalp mens koden ble skrevet, og som ikke beskytter godt mot framtidige regresjonsfeil, kan
   slettes når koden er ferdig. Spør deg selv før du legger til en test: vil noen savne den om et år?

Hentet fra postmottak og behandlingsflyt, tilpasset en app uten motor og flyt:

1. **Fakes framfor mocks.** Gatewayer har grensesnitt (`TilgangGateway`, `ArenaoppslagGateway`, `PdlGateway`). Lag små
   `object : XxxGateway { ... }` i testen med styrbar oppførsel. Det er ikke MockK i prosjektet; ikke legg det til
   uten grunn.
2. **Test gjennom API-et.** De fleste tester går via `testApplication` og treffer ekte ruter, ekte tilgangssjekk,
   ekte service og ekte SQL mot H2. Det beviser at delene henger sammen.
3. **Billigste test som beviser oppførselen.** Ren logikk uten IO (validering, mapping) testes direkte uten server.
4. **Én oppførsel per test.** Navngi etter scenario og forventet resultat, på norsk med æøå:
   `` `gir 403 når aap-tilgang avviser` ``.
5. **Lokale testdata.** Hver test oppretter egne data. `testApp` gir en ny in-memory-database per test
   (`jdbc:h2:mem:<uuid>`), så tester påvirker ikke hverandre.
6. **Test egen logikk, ikke biblioteker.** Ikke test Jackson, Ktor eller Hikari. Test klientens kontrakt (sti,
   payload, mapping) med `MockEngine` når du lager en ny gateway.

## Oppsett (se `AppTest.kt`)

- **Database:** `JdbcDataSource` med `MODE=PostgreSQL;DB_CLOSE_DELAY=-1`. `server(...)` kjører Flyway, så
  migrasjonene testes hver gang.
- **Autentisering:** `server(..., texasHttpClient = texasKlient)`. `texasKlient` er en `MockEngine` som svarer
  `{"active":true}`. Sett `System.setProperty("nais.token.introspection.endpoint", ...)` før appen starter.
- **Token:** `saksbehandlerToken()` lager en HS256-signert JWT med `NAVident` og en `oid` som er ulik `sub`,
  slik at `isClientCredentials()` gir `false`. Texas-mocken validerer ikke signaturen.
- **M2M-token:** for å teste avvisning, lag et token der `sub == oid` eller `idtyp = "app"`.
- **Tilgang:** fake `TilgangGateway` som gir tilgang bare til ett bestemt fødselsnummer. Bruk syntetiske
  11-sifrede nummer, aldri ekte.
- **PDL:** fake `PdlGateway` som returnerer flere identer for ett fødselsnummer. Bruk den til å teste at data
  lagret på et tidligere nummer blir funnet. `PdlGatewayTest` viser kontrakttest med `MockEngine`.
- **Roller:** fake `TilgangGateway.hentRoller` styrer hvem som har `Rolle.SAKSBEHANDLER_OPPFOLGING` (veileder) og
  `Rolle.BESLUTTER`. Gi rollen til flere
  NAV-identer når du tester fire øyne, så du skiller «mangler rolle» fra «vurderte selv».
- **Trigger (M2M):** `m2mToken(azpName)` i `AppTest`. Sett `System.setProperty("TILLATTE_TRIGGERE", ...)` i
  `@BeforeTest`.
- **Arenasaker:** fake `ArenaoppslagGateway.hentPersonidentForSak` styrer hvilken person som hører til hvilket
  saksnummer, og hvilke saker som ikke finnes i Arena.
- **Database i testen:** `testApp` gir `DataSource` som andre parameter. Bruk den til å telle rader når du tester
  at vurderinger ikke slettes.

## Ny gateway: kontrakttest

```kotlin
val engine = MockEngine { request ->
    assertThat(request.url.encodedPath).isEqualTo("/api/v1/person/historikk")
    respond("""{"harHistorikk":true}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
}
val gateway = ArenaoppslagGatewayImpl(HttpKlient.lag(engine), tokenProvider = fakeTokenProvider)
```

Sett `INTEGRASJON_XXX_URL`/`_SCOPE` som system properties i testen; `requiredConfigForKey` leser dem.

## Begrensninger med H2

H2 i PostgreSQL-modus støtter ikke alt (`JSONB`, `ON CONFLICT`, partielle indekser m.m.). Trenger en migrasjon
eller spørring slik syntaks, si fra til brukeren. Da bør vi innføre Testcontainers med ekte Postgres for
repository-testene, og tagge dem så de kan hoppes over uten Docker.

## Kjøre

```bash
./gradlew :app:test                                   # alle, ~10 s, uten Docker
./gradlew :app:test --tests '*AppTest'                # én klasse
./gradlew :app:test --tests '*AppTest.gir 403*'       # én test
```

Resultater: `app/build/test-results/test/*.xml`. Ved feil, les XML-en for stacktrace før du endrer kode.
