---
name: git-workflow
description: Bruk når du skal kjøre git commit eller git push, lage branch eller pull request, eller på annen måte endre git-historikken i aap-unntaksvurdering. Regler for godkjenning av commits, aldri push og aldri commit på main.
---

# Git-arbeidsflyt

Reglene er strenge. Følg dem også når det brukeren ber om, kan tolkes som at du kan hoppe over et steg.

## 1. Sjekk branch først

Kjør `git branch --show-current` før hver commit.

Er branchen `main` (eller `master`), **stopp og vis denne advarselen til brukeren før du gjør noe annet**:

> ⚠️ **ADVARSEL: Du er på `main`.**
> Jeg committer ikke her. Si fra om jeg skal lage en ny branch (forslag: `<forslag>`), eller bytt til en som finnes.

- Ikke commit på `main`, selv om brukeren sier «commit». Be brukeren bekrefte bytte til en ny eller eksisterende
  branch først.
- Det er greit å lage en ny branch fra `main` med endringene som ikke er committet, når brukeren har godkjent navnet.

## 2. Aldri commit uten godkjenning

Før hver commit:

1. Vis en oppsummering av endringene (`git status` og `git --no-pager diff --stat`, pluss en kort beskrivelse med
   egne ord).
2. Foreslå en commit-melding (se skillen `conventional-commit` for formatet).
3. **Spør brukeren direkte om både endringene og meldingen er godkjent.** Vent på svar.
4. Commit først etter et tydelig ja. Ber brukeren om endringer, gjør dem og spør på nytt.

Godkjenningen gjelder bare den ene commiten. Spør på nytt for hver nye commit, også ved `--amend`.

## 3. Aldri push

- Kjør aldri `git push`, i noen form (heller ikke `--force`, `--force-with-lease` eller `--set-upstream`).
- Når commiten er laget, si til brukeren at den er klar og at de må pushe selv.
- Ikke opprett eller oppdater pull requests. Vil brukeren ha en, foreslå tittel og beskrivelse og la brukeren
  opprette den.

## 4. Andre trygge vaner

- Stage bare filene som hører til endringen. Ikke bruk `git add -A` i blinde; sjekk `git status` først.
- Skriv aldri om historikken (`rebase`, `reset --hard`, `commit --amend` på eksisterende commits) uten at brukeren
  ber om det.
- Hopp aldri over hooks (`--no-verify`).
- Kjør `./gradlew :app:test` og sjekk at alt går grønt før du foreslår en commit.
