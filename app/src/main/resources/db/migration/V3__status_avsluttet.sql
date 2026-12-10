-- Relevans NEI avslutter behandlingen med status AVSLUTTET, uten beslutter. Den teller ikke som åpen behandling.
DROP INDEX uk_vurdering_11_12_apen_behandling;
CREATE UNIQUE INDEX uk_vurdering_11_12_apen_behandling ON vurdering_11_12 (arenasaksnummer)
    WHERE status NOT IN ('BESLUTTET', 'AVSLUTTET');
