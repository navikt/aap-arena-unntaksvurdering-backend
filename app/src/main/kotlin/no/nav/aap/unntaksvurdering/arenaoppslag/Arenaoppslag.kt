package no.nav.aap.unntaksvurdering.arenaoppslag

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import no.nav.aap.arenaoppslag.kontrakt.apiv1.HarHistorikkRequest
import no.nav.aap.arenaoppslag.kontrakt.apiv1.HarHistorikkResponse
import no.nav.aap.komponenter.config.requiredConfigForKey
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureOBOTokenProvider
import no.nav.aap.komponenter.server.auth.token
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.MdcKeys
import no.nav.aap.unntaksvurdering.Personident
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.tilgang.medTilgangTilPerson
import org.slf4j.MDC
import java.util.UUID

interface ArenaoppslagGateway : AutoCloseable {
    suspend fun harHistorikk(personident: Personident, token: OidcToken): HarHistorikkResponse
}

// Kaller med saksbehandlers OBO-token, slik arena-visningsklienten gjør. Da ser arenaoppslag hvem som
// spør. /api/v1/person/historikk sjekker ikke tilgang selv, så vi sjekker mot aap-tilgang først.
class ArenaoppslagGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureOBOTokenProvider,
) : ArenaoppslagGateway {
    private val baseUrl by lazy { requiredConfigForKey("INTEGRASJON_ARENAOPPSLAG_URL").trimEnd('/') }
    private val scope by lazy { requiredConfigForKey("INTEGRASJON_ARENAOPPSLAG_SCOPE") }

    override suspend fun harHistorikk(personident: Personident, token: OidcToken): HarHistorikkResponse {
        val oboToken = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(scope, token)) { "Mottok ikke OBO-token for aap-arenaoppslag" }
        }
        return httpClient.post("$baseUrl/api/v1/person/historikk") {
            bearerAuth(oboToken.token())
            header("Nav-CallId", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            contentType(ContentType.Application.Json)
            setBody(HarHistorikkRequest(personidentifikator = personident.verdi))
        }.body()
    }

    override fun close() = httpClient.close()
}

data class ArenaHistorikkRequest(val personident: String)
data class ArenaHistorikkResponse(val harHistorikk: Boolean)

fun Route.arenaRoutes(arenaoppslagGateway: ArenaoppslagGateway, tilgangGateway: TilgangGateway) {
    post("/arena/historikk") {
        val request = call.receive<ArenaHistorikkRequest>()
        medTilgangTilPerson(request.personident, tilgangGateway) { personident ->
            val svar = arenaoppslagGateway.harHistorikk(personident, call.token())
            call.respond(ArenaHistorikkResponse(harHistorikk = svar.harHistorikk))
        }
    }
}
