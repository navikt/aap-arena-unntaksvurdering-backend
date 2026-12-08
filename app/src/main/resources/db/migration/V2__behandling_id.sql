-- En arenasak kan ha flere 11-12-vurderinger (behandlinger), men bare én som ikke er besluttet.
ALTER TABLE vurdering_11_12 ADD COLUMN behandling_id UUID;
UPDATE vurdering_11_12 SET behandling_id = gen_random_uuid();
ALTER TABLE vurdering_11_12 ALTER COLUMN behandling_id SET NOT NULL;
ALTER TABLE vurdering_11_12 ADD CONSTRAINT uk_vurdering_11_12_behandling_id UNIQUE (behandling_id);

ALTER TABLE vurdering_11_12 DROP CONSTRAINT uk_vurdering_11_12_arenasaksnummer;
CREATE INDEX idx_vurdering_11_12_arenasaksnummer ON vurdering_11_12 (arenasaksnummer);

-- Stopper to åpne behandlinger på samme sak, også ved samtidige kall
CREATE UNIQUE INDEX uk_vurdering_11_12_apen_behandling ON vurdering_11_12 (arenasaksnummer)
    WHERE status <> 'BESLUTTET';
