package no.nav.aap.unntaksvurdering

import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.unntaksvurdering.arkivering.DokarkivGateway
import no.nav.aap.unntaksvurdering.arkivering.OpprettJournalpostRequest
import no.nav.aap.unntaksvurdering.arkivering.OpprettJournalpostRespons
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Husker journalpostene som er opprettet, og skriver PDF og JSON til [lagreFilerI] når den er satt. Som Joark svarer den med duplikat på samme eksternReferanseId.
 */
class FakeDokarkivGateway(private val lagreFilerI: Path? = null) : DokarkivGateway {
    val journalposter = CopyOnWriteArrayList<OpprettJournalpostRequest>()
    var feiler = false

    override suspend fun opprettJournalpost(request: OpprettJournalpostRequest, token: OidcToken): OpprettJournalpostRespons {
        check(!feiler) { "Dokarkiv er nede" }
        val finnesFraFør = journalposter.any { it.eksternReferanseId == request.eksternReferanseId }
        if (!finnesFraFør) {
            journalposter += request
            lagreFilerI?.let { mappe ->
                Files.createDirectories(mappe)
                request.dokumenter.flatMap { it.dokumentvarianter }.forEach { Files.write(mappe.resolve(it.filnavn), it.fysiskDokument) }
            }
        }
        return OpprettJournalpostRespons("123456", journalpostferdigstilt = true, duplikat = finnesFraFør)
    }

    override fun close() {}
}
