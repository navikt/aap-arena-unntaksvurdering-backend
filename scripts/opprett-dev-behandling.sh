#!/usr/bin/env bash
# Oppretter en 11-12-behandling på en arenasak i dev-gcp, slik triggeren gjør.
# Henter M2M-token fra azure-token-generator, som står i TILLATTE_TRIGGERE i .nais/dev.yaml.
# Krever naisdevice. Bruk: ./scripts/opprett-dev-behandling.sh 2024-101
set -euo pipefail

BASE_URL="https://aap-unntaksvurdering.intern.dev.nav.no"
AUDIENCE="dev-gcp:aap:unntaksvurdering"
TOKEN_URL="https://azure-token-generator.intern.dev.nav.no/api/public/m2m"

SAKSNUMMER="${1:-}"
if [[ ! "$SAKSNUMMER" =~ ^[0-9]{4}-[0-9]+$ ]]; then
  echo "Bruk: $0 <arenasaksnummer>  (format år-løpenummer, f.eks. 2024-101)" >&2
  exit 1
fi

if ! SVAR=$(curl -fsS -X POST "$TOKEN_URL" -d "aud=$AUDIENCE"); then
  echo "ERROR: Fikk ikke token fra azure-token-generator. Er naisdevice tilkoblet?" >&2
  exit 1
fi

# Svaret er enten et rått token eller JSON med access_token
if [[ "$SVAR" == \{* ]]; then
  TOKEN=$(printf '%s' "$SVAR" | jq -r '.access_token')
else
  TOKEN="$SVAR"
fi

if [[ -z "$TOKEN" || "$TOKEN" == "null" ]]; then
  echo "ERROR: Fant ikke token i svaret fra azure-token-generator" >&2
  exit 1
fi

BODY=$(mktemp)
trap 'rm -f "$BODY"' EXIT

STATUS=$(curl -sS -o "$BODY" -w '%{http_code}' -X POST \
  -H "Authorization: Bearer $TOKEN" \
  "$BASE_URL/api/11-12/$SAKSNUMMER/opprett")

case "$STATUS" in
  201) echo "Opprettet behandling på arenasak $SAKSNUMMER:" ;;
  200) echo "Arenasak $SAKSNUMMER har allerede en åpen behandling:" ;;
  *)   echo "ERROR: Fikk status $STATUS:" >&2; cat "$BODY" >&2; echo >&2; exit 1 ;;
esac

if command -v jq >/dev/null; then jq . "$BODY"; else cat "$BODY"; echo; fi
