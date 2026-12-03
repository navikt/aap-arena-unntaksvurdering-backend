-- Én 11-12-vurdering per arenasak. Personident lagres ved opprettelse og brukes til tilgangskontroll.
CREATE TABLE vurdering_11_12
(
    id               BIGSERIAL PRIMARY KEY,
    arenasaksnummer  VARCHAR(20)  NOT NULL,
    personident      VARCHAR(11)  NOT NULL,
    status           VARCHAR(30)  NOT NULL,
    opprettet_tid    TIMESTAMP(3) NOT NULL,
    CONSTRAINT uk_vurdering_11_12_arenasaksnummer UNIQUE (arenasaksnummer)
);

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
    vurdering_11_12_id    BIGINT       NOT NULL REFERENCES vurdering_11_12 (id),
    relevans_vurdering_id BIGINT       NOT NULL REFERENCES relevans_vurdering (id),
    aktiv                 BOOLEAN      NOT NULL,
    opprettet_tid         TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_relevans_grunnlag_vurdering_11_12 ON relevans_grunnlag (vurdering_11_12_id);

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
    vurdering_11_12_id  BIGINT       NOT NULL REFERENCES vurdering_11_12 (id),
    vilkar_vurdering_id BIGINT       NOT NULL REFERENCES vilkar_vurdering (id),
    aktiv               BOOLEAN      NOT NULL,
    opprettet_tid       TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_vilkar_grunnlag_vurdering_11_12 ON vilkar_grunnlag (vurdering_11_12_id);

-- Beslutters avgjørelser. Bare nye rader, aldri endring eller sletting, så historikken over tilbakesendinger består.
CREATE TABLE beslutning
(
    id                 BIGSERIAL PRIMARY KEY,
    vurdering_11_12_id BIGINT       NOT NULL REFERENCES vurdering_11_12 (id),
    utfall             VARCHAR(30)  NOT NULL,
    kommentar          TEXT,
    besluttet_av       VARCHAR(20)  NOT NULL,
    opprettet_tid      TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_beslutning_vurdering_11_12 ON beslutning (vurdering_11_12_id);
