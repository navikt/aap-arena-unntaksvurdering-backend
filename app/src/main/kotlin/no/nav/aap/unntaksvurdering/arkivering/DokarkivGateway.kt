package no.nav.aap.unntaksvurdering.arkivering

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import no.nav.aap.komponenter.config.requiredConfigForKey
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureOBOTokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.MdcKeys
import org.slf4j.MDC
import java.util.UUID

data class OpprettJournalpostRequest(
    val journalposttype: String,
    val tema: String,
    val tittel: String,
    val journalfoerendeEnhet: String,
    val eksternReferanseId: String,
    val bruker: JournalpostBruker,
    val sak: JournalpostSak,
    val dokumenter: List<JournalpostDokument>,
)

data class JournalpostBruker(val id: String, val idType: String)
data class JournalpostSak(val sakstype: String, val fagsakId: String, val fagsaksystem: String)
data class JournalpostDokument(val tittel: String, val brevkode: String, val dokumentvarianter: List<DokumentVariant>)

/** [fysiskDokument] serialiseres som base64. */
data class DokumentVariant(
    val filtype: String,
    val variantformat: String,
    val filnavn: String,
    val fysiskDokument: ByteArray,
)

data class OpprettJournalpostRespons(
    val journalpostId: String,
    val journalpostferdigstilt: Boolean = false,
    /** `true` når Joark allerede hadde en journalpost med samme eksternReferanseId (409). */
    val duplikat: Boolean = false,
)

private data class JoarkSvar(val journalpostId: String, val journalpostferdigstilt: Boolean = false)

interface DokarkivGateway : AutoCloseable {
    suspend fun opprettJournalpost(request: OpprettJournalpostRequest, token: OidcToken): OpprettJournalpostRespons
}

/**
 * Journalfører med saksbehandlers OBO-token. Joark har duplikatkontroll på eksternReferanseId og svarer 409 med
 * den opprinnelige journalposten, så et nytt forsøk etter en delvis feil gir ingen dobbel arkivering.
 */
class DokarkivGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureOBOTokenProvider,
) : DokarkivGateway {
    private val baseUrl by lazy { requiredConfigForKey("INTEGRASJON_DOKARKIV_URL").trimEnd('/') }
    private val scope by lazy { requiredConfigForKey("INTEGRASJON_DOKARKIV_SCOPE") }

    override suspend fun opprettJournalpost(
        request: OpprettJournalpostRequest,
        token: OidcToken,
    ): OpprettJournalpostRespons {
        val oboToken = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(scope, token)) { "Mottok ikke OBO-token for dokarkiv" }
        }
        val respons = httpClient.post("$baseUrl/rest/journalpostapi/v1/journalpost?forsoekFerdigstill=true") {
            bearerAuth(oboToken.token())
            header("Nav-Callid", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            contentType(ContentType.Application.Json)
            setBody(request)
            expectSuccess = false
        }
        val duplikat = respons.status == HttpStatusCode.Conflict
        check(duplikat || respons.status == HttpStatusCode.OK || respons.status == HttpStatusCode.Created) {
            "Uventet svar fra dokarkiv: ${respons.status}"
        }
        val svar: JoarkSvar = respons.body()
        return OpprettJournalpostRespons(svar.journalpostId, svar.journalpostferdigstilt, duplikat)
    }

    override fun close() = httpClient.close()
}
