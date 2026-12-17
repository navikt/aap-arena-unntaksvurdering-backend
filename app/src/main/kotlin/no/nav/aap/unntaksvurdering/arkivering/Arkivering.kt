package no.nav.aap.unntaksvurdering.arkivering

import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.unntaksvurdering.DefaultJsonMapper

private const val TITTEL = "Vurdering av unntak etter folketrygdloven § 11-12"

const val BREVKODE_11_12 = "ARENA_AAP_11_12_VURDERING"

/**
 * Journalfører [dokument] som notat på arenasaken, med PDF/A som arkivvariant og JSON som maskinlesbar original.
 * Journalposten får behandlingId som eksternReferanseId, så Joark stopper doble journalposter for samme behandling.
 */
suspend fun DokarkivGateway.arkiver(
    dokument: Arkivdokument1112,
    journalfoerendeEnhet: String,
    token: OidcToken,
): OpprettJournalpostRespons {
    val filnavn = "unntaksvurdering-11-12-${dokument.behandlingId}"
    val json = DefaultJsonMapper.objectMapper().writerWithDefaultPrettyPrinter().writeValueAsBytes(dokument)
    val request = OpprettJournalpostRequest(
        journalposttype = "NOTAT",
        tema = "AAP",
        tittel = TITTEL,
        journalfoerendeEnhet = journalfoerendeEnhet,
        eksternReferanseId = dokument.behandlingId.toString(),
        bruker = JournalpostBruker(dokument.bruker.fødselsnummer, "FNR"),
        sak = JournalpostSak("FAGSAK", dokument.sak.arenaSakId, "AO01"),
        dokumenter = listOf(
            JournalpostDokument(
                tittel = TITTEL,
                brevkode = BREVKODE_11_12,
                dokumentvarianter = listOf(
                    DokumentVariant("PDFA", "ARKIV", "$filnavn.pdf", lagPdfA(dokument)),
                    DokumentVariant("JSON", "ORIGINAL", "$filnavn.json", json),
                ),
            ),
        ),
    )
    return opprettJournalpost(request, token)
}
