-- Gjeldende vedtak i Arena da den nattlige jobben opprettet behandlingen. Null når behandlingen er opprettet av
-- triggeren, som ikke kjenner vedtaket.
ALTER TABLE behandling_11_12
    ADD COLUMN arena_vedtak_id BIGINT;

-- Bare én behandling per vedtak, så jobben ikke lager en ny behandling hver natt etter at den forrige er avsluttet
CREATE UNIQUE INDEX uk_behandling_11_12_vedtak ON behandling_11_12 (arenasaksnummer, arena_vedtak_id)
    WHERE arena_vedtak_id IS NOT NULL;
