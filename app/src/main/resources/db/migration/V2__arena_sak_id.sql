-- Arenas interne sakId, brukes til å knytte det arkiverte dokumentet til saken i Arena. Null for behandlinger
-- opprettet før kolonnen kom til.
ALTER TABLE behandling_11_12 ADD COLUMN arena_sak_id VARCHAR(32);
