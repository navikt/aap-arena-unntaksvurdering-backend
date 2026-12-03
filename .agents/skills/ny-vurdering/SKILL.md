---
name: ny-vurdering
description: Oppskrift for ny grunnlags- eller vurderingstype i aap-unntaksvurdering - Flyway-migrasjon, domenemodell, repository med rå JDBC, service med transaksjon, endepunkt med tilgangskontroll og test. Bruk når noe nytt skal lagres og hentes for en person. Ikke for motor eller flyt; appen har ingen av delene.
---

# Ny grunnlags- eller vurderingstype

Mønsteret er hentet fra behandlingsflyt sitt `nytt-grunnlag`, men forenklet: ingen behandling, ingen motor, ingen
`RepositoryRegistry`, ingen in-memory-repository. Data knyttes til en person (eller en sak, når det kommer).
`notat/` er en fungerende mal for de enkleste tilfellene.

## Begreper

- **Grunnlag:** fakta vi har hentet eller fått inn, for eksempel fra Arena. Kan lagres for sporbarhet.
- **Vurdering:** saksbehandlers vurdering med begrunnelse, hvem som vurderte og når.
- **Historikk:** vi overskriver aldri en vurdering. Ny vurdering setter den forrige til `aktiv = false` og
  setter inn en ny rad. Da kan vi vise hvem som mente hva, og når.

## Steg

### 1. Migrasjon

Ny fil `app/src/main/resources/db/migration/V<n>__<beskrivelse>.sql`. Endre aldri en eksisterende migrasjon.

```sql
CREATE TABLE unntak_vurdering
(
    id            BIGSERIAL PRIMARY KEY,
    personident   VARCHAR(11)  NOT NULL,
    aktiv         BOOLEAN      NOT NULL DEFAULT TRUE,
    begrunnelse   TEXT         NOT NULL,
    er_oppfylt    BOOLEAN      NOT NULL,
    vurdert_av    VARCHAR(20)  NOT NULL,
    opprettet_tid TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_unntak_vurdering_personident ON unntak_vurdering (personident);
```

Testene kjører Flyway mot H2 i PostgreSQL-modus. Unngå syntaks H2 ikke forstår: `JSONB`, `ON CONFLICT` og
partielle indekser (`... WHERE aktiv`). Derfor sikrer repositoryet at bare én rad er aktiv, ikke en partiell unik
indeks. Trenger du slik syntaks, si fra til brukeren: da må repository-testene over på Testcontainers.

### 2. Domene

`app/src/main/kotlin/no/nav/aap/unntaksvurdering/<feature>/<Xxx>Vurdering.kt`:

```kotlin
data class UnntakVurdering(
    val begrunnelse: String,
    val erOppfylt: Boolean,
    val vurdertAv: String,
    val opprettetTid: LocalDateTime,
)
```

Bruk `Personident` som parameter, ikke `String`. Den validerer formatet og maskerer seg selv i logger.

### 3. Repository

`<Xxx>Repository(private val connection: Connection)`. Får en åpen connection, åpner aldri egne transaksjoner.

```kotlin
fun lagre(personident: Personident, vurdering: UnntakVurdering) {
    connection.prepareStatement("UPDATE unntak_vurdering SET aktiv = FALSE WHERE personident = ? AND aktiv")
        .use { stmt -> stmt.setString(1, personident.verdi); stmt.executeUpdate() }
    connection.prepareStatement(insert).use { stmt -> /* setString/setBoolean/setTimestamp */ stmt.executeUpdate() }
}

fun hentAktiv(identer: List<Personident>): UnntakVurdering? = ...   // WHERE personident = ANY (?) AND aktiv
fun hentHistorikk(identer: List<Personident>): List<UnntakVurdering> = ...   // ORDER BY opprettet_tid DESC
```

- **Lagre på oppgitt ident, hent på alle identer.** Personen kan ha byttet fødselsnummer. Hent-metoder tar
  `List<Personident>` og bruker `stmt.setArray(1, connection.createArrayOf("VARCHAR", ...))` med `= ANY (?)`.
  Se `NotatRepository.hent`.
- **Deaktivering ved ny vurdering** må også gå på alle identer, ellers kan en gammel vurdering på et tidligere
  fødselsnummer bli liggende aktiv. `lagre` tar da både oppgitt ident og alle identer.

- Bare `?`-parametere. Aldri strengkonkatenering av input i SQL.
- SQL som `@Language("PostgreSQL")`-konstanter i `companion object`.
- Bruk `ResultSet.map { }` fra `database/Database.kt` for lister.
- `getBoolean`/`getInt` gir `false`/`0` for `NULL`. Sjekk `wasNull()` hvis kolonnen kan være null.

### 4. Service

```kotlin
class UnntakService(private val database: Database, private val pdlGateway: PdlGateway) {
    suspend fun lagre(personident: Personident, vurdering: UnntakVurdering) {
        val alleIdenter = pdlGateway.hentAlleIdenter(personident)   // før transaksjonen
        database.transaksjon { con -> UnntakRepository(con).lagre(personident, alleIdenter, vurdering) }
    }
}
```

Deaktivering og innsetting skjer i samme `transaksjon { }`, så de committes sammen eller ikke i det hele tatt.
Trenger du data fra arenaoppslag eller andre tjenester, hent dem **før** transaksjonen. Ikke hold en
databasetransaksjon åpen mens du venter på HTTP.

### 5. Endepunkt

`<Xxx>Routes.kt`, registrert i `App.kt` under `route("/api")`:

```kotlin
post("/unntak/vurdering") {
    val request = call.receive<LagreUnntakRequest>()
    // valider felter (lengde, påkrevde verdier) før tilgangssjekken -> 400
    medTilgangTilPerson(request.personident, tilgangGateway) { personident ->
        unntakService.lagre(personident, request.tilDomene(vurdertAv = call.bruker().ident))
        call.respond(HttpStatusCode.Created)
    }
}
post("/unntak/vurdering/hent") { ... }   // lesing går også gjennom medTilgangTilPerson
```

- Personident i body, aldri i URL.
- `vurdertAv` hentes fra tokenet (`call.bruker().ident`), aldri fra request-body.
- Map domene til DTO før du svarer.

### 6. Tester

Se skillen `testing`. Minimum:
- lagre og hent via API når fake-tilgang sier ja
- 403 når fake-tilgang sier nei
- ny vurdering gjør den forrige inaktiv (hent aktiv gir den nye, historikk gir begge)
- vurdering lagret på tidligere fødselsnummer blir funnet via nytt (fake `PdlGateway` returnerer begge)

### 7. Verifiser

`./gradlew :app:test`.
