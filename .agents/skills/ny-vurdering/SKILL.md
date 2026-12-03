---
name: ny-vurdering
description: Grunnlag og vurdering i aap-unntaksvurdering - hva begrepene betyr, aktiv-mønsteret der vurderinger aldri slettes, beslutningsfeltene, og oppskrift for nytt skjema med migrasjon, repository, service, endepunkt og test. Bruk når et skjema skal legges til eller endres. Ikke for motor eller flyt; appen har ingen av delene.
---

# Grunnlag og vurdering

Mønsteret kommer fra behandlingsflyt (`SykdomRepositoryImpl`, `repository/AGENTS.md`) og postmottak, men uten
motor, steg, avklaringsbehov, `RepositoryRegistry` og in-memory-repositories. Malen her er `relevans/`.

## Begreper

| Begrep | Hos oss | I behandlingsflyt |
|---|---|---|
| **11-12-vurdering** | Saken (`vurdering_11_12`), én per arenasaksnummer. Grunnlagene henger på den. | Behandlingen |
| **Vurdering** | Saksbehandlers (eller Kelvins) svar på ett skjema: feltene, `vurdert_av`, `opprettet_tid`, `besluttet_av`, `besluttet_tid` | `XXX_VURDERING` |
| **Grunnlag** | Rad som peker fra 11-12-vurderingen til gjeldende vurdering for ett skjema, med `aktiv` | `XXX_GRUNNLAG` |
| **Sporing** | `Sporing`-klassen: hvem vurderte, når, og hvem besluttet | `vurdertAv`, `opprettet` |

Hvert skjema har to tabeller: `<skjema>_vurdering` og `<skjema>_grunnlag`. Domeneklassene heter
`<Skjema>Vurdering`, og repositoryet `<Skjema>Repository`.

## Reglene

1. **Vurderinger slettes eller endres aldri.** De er historikken: hvem mente hva, og når.
2. **Ny vurdering = deaktiver + insert**, i samme transaksjon:
   - `UPDATE <skjema>_grunnlag SET aktiv = FALSE WHERE vurdering_11_12_id = ? AND aktiv`
   - `INSERT INTO <skjema>_vurdering ...` (ny rad)
   - `INSERT INTO <skjema>_grunnlag (..., aktiv) VALUES (..., TRUE)` som peker på den nye raden
3. **Les alltid via aktivt grunnlag:** `JOIN <skjema>_vurdering ... WHERE g.vurdering_11_12_id = ? AND g.aktiv`.
4. **Høyst én aktiv grunnlagsrad per 11-12-vurdering og skjema.** Repositoryet sikrer det med deaktiver-før-insert.
   Vi bruker ikke partiell unik indeks, fordi H2 i testene ikke støtter den.
5. **Eneste tillatte `UPDATE` på en vurderingsrad:** `besluttet_av` og `besluttet_tid`, og bare fra tomt til satt
   (`WHERE besluttet_av IS NULL`), og bare ved godkjenning. Tilbakesending rører ikke vurderingene; den lagres i
   `beslutning`-tabellen.
6. **Automatiske vurderinger** bruker `VurdertAv.KELVIN` som `vurdert_av`. Eksempel: relevans `JA` ved opprettelse.
7. **`vurdert_av` og `besluttet_av` hentes fra tokenet** (`call.bruker().ident`), aldri fra request-body.

## Oppskrift for nytt skjema

1. **Migrasjon** `app/src/main/resources/db/migration/V<n>__<skjema>.sql`. Kopier `relevans_vurdering` og
   `relevans_grunnlag` fra `V1__vurdering_11_12.sql`, bytt feltene. Endre aldri en migrasjon som er deployet. Unngå
   syntaks H2 ikke forstår (`JSONB`, `ON CONFLICT`, partielle indekser).
2. **Domene og repository** i `<skjema>/<Skjema>Repository.kt`: data class med feltene + `sporing: Sporing`, og
   `hentAktiv`, `lagre` og `beslutt` som i `RelevansRepository`. Enum lagres som `name` i `VARCHAR`.
   - Bare `?`-parametere. Ingen strengkonkatenering av input i SQL.
   - `getBoolean`/`getInt` gir `false`/`0` for `NULL`; bruk `wasNull()` når kolonnen kan være tom.
3. **Service:** legg `hent<Skjema>` og `lagre<Skjema>` i `Vurdering1112Service`. `lagre` må låse saken med
   `hentOgLås` og avvise med `LagreResultat.IkkeRedigerbar` når `!status.kanVurderes`. Ta skjemaet med i `godkjenn`
   og i `vurdertAv` (fire øyne). Påvirker skjemaet status, gjør det i samme transaksjon.
4. **Ruter** i `Vurdering1112Routes.kt`: `GET /api/11-12/{saksnummer}/<skjema>` gir `{ vurdering: ... | null }`,
   `POST` lagrer og krever `harVeilederrolle`. Begge går gjennom `medTilgangTilSak`. Valider request (lengde, avhengige felt) og svar 400 før
   tilgangssjekken. Map til DTO; returner aldri domeneklassen.
5. **Tester** i `AppTest` (se skillen `testing`), bare det som gir verdi over tid:
   - ny vurdering deaktiverer den forrige uten å slette den (tell rader i databasen)
   - valideringsregler som er spesielle for skjemaet
6. **Dokumentasjon:** oppdater domeneavsnittet i `AGENTS.md` hvis skjemaet endrer status eller beslutning.
7. **Verifiser:** `./gradlew :app:test`, og gjerne `./gradlew :app:runTestApp` mot ekte Postgres.
