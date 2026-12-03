package no.nav.aap.unntaksvurdering.notat

import no.nav.aap.unntaksvurdering.Personident
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.pdl.PdlGateway

class NotatService(private val database: Database, private val pdlGateway: PdlGateway) {
    // Lagrer på identen saksbehandler oppga. Henting slår opp alle identer, så notatet følger personen
    // også etter at fødselsnummeret er byttet.
    suspend fun lagre(personident: Personident, tekst: String, navIdent: String): Long =
        database.transaksjon { con -> NotatRepository(con).lagre(personident, tekst, navIdent) }

    suspend fun hent(personident: Personident): List<Notat> {
        // Hentes før transaksjonen, så vi ikke holder en connection mens vi venter på PDL
        val alleIdenter = pdlGateway.hentAlleIdenter(personident)
        return database.transaksjon { con -> NotatRepository(con).hent(alleIdenter) }
    }
}
