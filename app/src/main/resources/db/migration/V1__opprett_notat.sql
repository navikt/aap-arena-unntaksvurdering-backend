CREATE TABLE notat
(
    id            BIGSERIAL PRIMARY KEY,
    personident   VARCHAR(11)  NOT NULL,
    tekst         TEXT         NOT NULL,
    opprettet_av  VARCHAR(20)  NOT NULL,
    opprettet_tid TIMESTAMP(3) NOT NULL
);

CREATE INDEX idx_notat_personident ON notat (personident);
