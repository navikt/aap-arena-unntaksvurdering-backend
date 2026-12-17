-- Én behandling av 11-12 på en arenasak. En sak kan ha flere behandlinger, men bare én som ikke er avsluttet.
-- Personident lagres ved opprettelse og brukes til tilgangskontroll.
CREATE TABLE behandling_11_12
(
    behandling_id   UUID PRIMARY KEY,
    arenasaksnummer VARCHAR(20)  NOT NULL,
    personident     VARCHAR(11)  NOT NULL,
    status          VARCHAR(30)  NOT NULL,
    opprettet_tid   TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_behandling_11_12_arenasaksnummer ON behandling_11_12 (arenasaksnummer);

-- Stopper to åpne behandlinger på samme sak, også ved samtidige kall
CREATE UNIQUE INDEX uk_behandling_11_12_apen ON behandling_11_12 (arenasaksnummer)
    WHERE status NOT IN ('BESLUTTET', 'AVSLUTTET');

-- Skjema 1: Er det relevant å vurdere unntak etter § 11-12
CREATE TABLE relevans_vurdering
(
    id            BIGSERIAL PRIMARY KEY,
    relevans      VARCHAR(50)  NOT NULL,
    begrunnelse   TEXT,
    vurdert_av    VARCHAR(20)  NOT NULL,
    opprettet_tid TIMESTAMP(3) NOT NULL,
    besluttet_av  VARCHAR(20),
    besluttet_tid TIMESTAMP(3)
);

CREATE TABLE relevans_grunnlag
(
    id                    BIGSERIAL PRIMARY KEY,
    behandling_id         UUID         NOT NULL REFERENCES behandling_11_12 (behandling_id),
    relevans_vurdering_id BIGINT       NOT NULL REFERENCES relevans_vurdering (id),
    aktiv                 BOOLEAN      NOT NULL,
    opprettet_tid         TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_relevans_grunnlag_behandling ON relevans_grunnlag (behandling_id);

-- Bare ett gjeldende grunnlag per behandling
CREATE UNIQUE INDEX uk_relevans_grunnlag_aktiv ON relevans_grunnlag (behandling_id) WHERE aktiv;

-- Skjema 2: Vilkårsvurdering § 11-12
CREATE TABLE vilkar_vurdering
(
    id                            BIGSERIAL PRIMARY KEY,
    vilkarsvurdering              TEXT         NOT NULL,
    er_i_arbeid                   BOOLEAN      NOT NULL,
    -- Bare ett av disse besvares, avhengig av er_i_arbeid
    er_naer_ved_a_oke_arbeidsevne BOOLEAN,
    er_naer_ved_a_komme_i_arbeid  BOOLEAN,
    deltar_pa_opplaeringstiltak   BOOLEAN      NOT NULL,
    opplaeringstiltak_sluttdato   DATE,
    begrunnelse_til_brev          VARCHAR(50)  NOT NULL,
    brevtekst                     TEXT         NOT NULL,
    vurdert_av                    VARCHAR(20)  NOT NULL,
    opprettet_tid                 TIMESTAMP(3) NOT NULL,
    besluttet_av                  VARCHAR(20),
    besluttet_tid                 TIMESTAMP(3)
);

CREATE TABLE vilkar_grunnlag
(
    id                  BIGSERIAL PRIMARY KEY,
    behandling_id       UUID         NOT NULL REFERENCES behandling_11_12 (behandling_id),
    vilkar_vurdering_id BIGINT       NOT NULL REFERENCES vilkar_vurdering (id),
    aktiv               BOOLEAN      NOT NULL,
    opprettet_tid       TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_vilkar_grunnlag_behandling ON vilkar_grunnlag (behandling_id);

-- Bare ett gjeldende grunnlag per behandling
CREATE UNIQUE INDEX uk_vilkar_grunnlag_aktiv ON vilkar_grunnlag (behandling_id) WHERE aktiv;

-- Beslutters avgjørelser. Bare nye rader, aldri endring eller sletting, så historikken over tilbakesendinger består.
CREATE TABLE beslutning
(
    id            BIGSERIAL PRIMARY KEY,
    behandling_id UUID         NOT NULL REFERENCES behandling_11_12 (behandling_id),
    utfall        VARCHAR(30)  NOT NULL,
    kommentar     TEXT,
    besluttet_av  VARCHAR(20)  NOT NULL,
    opprettet_tid TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_beslutning_behandling ON beslutning (behandling_id);
