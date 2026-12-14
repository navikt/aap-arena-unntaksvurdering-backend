package no.nav.aap.unntaksvurdering.arenaoppslag

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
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
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureM2MTokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureOBOTokenProvider
import no.nav.aap.komponenter.server.auth.token
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.MdcKeys
import no.nav.aap.unntaksvurdering.Personident
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.tilgang.medTilgangTilPerson
import no.nav.aap.unntaksvurdering.vurdering1112.Arenasaksnummer
import org.slf4j.MDC
import java.util.UUID

interface ArenaoppslagGateway : AutoCloseable {
    suspend fun harHistorikk(personident: Personident, token: OidcToken): HarHistorikkResponse

    /**
     * Personen bak arenasaken og Arenas interne sakId, eller `null` hvis saken ikke finnes.
     */
    suspend fun hentSak(arenasaksnummer: Arenasaksnummer): ArenaSak?
}

data class ArenaSak(val personident: Personident, val sakId: String)

// Kaller med saksbehandlers OBO-token når vi har det, slik arena-visningsklienten gjør. Da ser arenaoppslag hvem
// som spør. /api/v1/person/historikk sjekker ikke tilgang selv, så vi sjekker mot aap-tilgang først.
// Oppslag uten saksbehandler (opprettelse fra trigger) bruker M2M-token.
class ArenaoppslagGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureOBOTokenProvider,
    private val m2mTokenProvider: TokenProvider = AzureM2MTokenProvider,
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

    override suspend fun hentSak(arenasaksnummer: Arenasaksnummer): ArenaSak? {
        val m2mToken = runInterruptible(Dispatchers.IO) {
            requireNotNull(m2mTokenProvider.getToken(scope, null)) { "Mottok ikke M2M-token for aap-arenaoppslag" }
        }
        val respons = httpClient.get("$baseUrl/api/v1/sak/${arenasaksnummer.verdi}") {
            bearerAuth(m2mToken.token())
            header("Nav-CallId", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            expectSuccess = false
        }
        if (respons.status == HttpStatusCode.NotFound) return null
        check(respons.status == HttpStatusCode.OK) { "Uventet svar fra arenaoppslag: ${respons.status}" }
        val sak: ArenaSakSvar = respons.body()
        val personident = requireNotNull(Personident.fraString(sak.person.fodselsnummer)) {
            "Ugyldig fødselsnummer på arenasak fra arenaoppslag"
        }
        return ArenaSak(personident, sak.sakId)
    }

    override fun close() = httpClient.close()
}

// Bare feltene vi trenger fra ArenaSakMedVedtakResponse, så endringer i resten av kontrakten ikke påvirker oss
private data class ArenaSakSvar(val sakId: String, val person: ArenaSakPersonSvar)
private data class ArenaSakPersonSvar(val fodselsnummer: String)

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
