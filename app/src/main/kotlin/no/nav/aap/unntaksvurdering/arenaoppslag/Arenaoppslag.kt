package no.nav.aap.unntaksvurdering.arenaoppslag

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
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
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.time.LocalDate
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

interface ArenaoppslagGateway : AutoCloseable {
    suspend fun harHistorikk(personident: Personident, token: OidcToken): HarHistorikkResponse

    /**
     * Personen bak arenasaken, eller `null` hvis saken ikke finnes.
     */
    suspend fun hentPersonidentForSak(arenasaksnummer: Arenasaksnummer): Personident?

    /**
     * Saker som snart trenger en vurdering av unntak etter § 11-12, regnet ut av arenaoppslag ved hvert kall.
     */
    suspend fun hentUnntaksvurderingskandidater(): List<Unntaksvurderingskandidat>
}

/**
 * @property frist datoen som gjorde saken til kandidat: ordinær maksdato, eller til-dato for gjeldende vedtak når
 * unntak allerede er innvilget. Kandidaten forsvinner fra lista fra arenaoppslag dagen etter fristen.
 */
data class Unntaksvurderingskandidat(
    val arenasaksnummer: Arenasaksnummer,
    val arenaVedtakId: Long,
    val frist: LocalDate,
)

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

    override suspend fun hentPersonidentForSak(arenasaksnummer: Arenasaksnummer): Personident? {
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
        return requireNotNull(Personident.fraString(sak.person.fodselsnummer)) {
            "Ugyldig fødselsnummer på arenasak fra arenaoppslag"
        }
    }

    override suspend fun hentUnntaksvurderingskandidater(): List<Unntaksvurderingskandidat> {
        val m2mToken = runInterruptible(Dispatchers.IO) {
            requireNotNull(m2mTokenProvider.getToken(scope, null)) { "Mottok ikke M2M-token for aap-arenaoppslag" }
        }
        val respons = httpClient.get("$baseUrl/api/v1/unntaksvurderingskandidater") {
            bearerAuth(m2mToken.token())
            header("Nav-CallId", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            // arenaoppslag går gjennom alle løpende vedtak, så kallet tar lengre tid enn vanlige oppslag
            timeout { requestTimeoutMillis = KANDIDATER_TIDSAVBRUDD.inWholeMilliseconds }
            // Ellers tar Ktor med svarteksten i exceptionen, og den logges av jobben
            expectSuccess = false
        }
        check(respons.status == HttpStatusCode.OK) { "Uventet svar fra arenaoppslag: ${respons.status}" }
        val svar: KandidaterSvar = respons.body()
        return svar.kandidater.mapNotNull { it.tilKandidat() }
    }

    override fun close() = httpClient.close()
}

private val KANDIDATER_TIDSAVBRUDD = 1.minutes

// Bare feltene vi trenger fra ArenaSakMedVedtakResponse, så endringer i resten av kontrakten ikke påvirker oss
private data class ArenaSakSvar(val person: ArenaSakPersonSvar)
private data class ArenaSakPersonSvar(val fodselsnummer: String)

// Bare feltene vi trenger fra UnntaksvurderingskandidaterResponse. Kontrakten er ikke publisert med typen ennå.
private data class KandidaterSvar(val kandidater: List<KandidatSvar>)
private data class KandidatSvar(
    val saksnummer: String,
    val kvotetype: String,
    val maxdatoOrdinaer: LocalDate,
    val gjeldendeVedtak: GjeldendeVedtakSvar,
) {
    fun tilKandidat(): Unntaksvurderingskandidat? {
        val arenasaksnummer = Arenasaksnummer.fraString(saksnummer)
        val frist = when (kvotetype) {
            "ORDINAER" -> maxdatoOrdinaer
            "UNNTAK" -> gjeldendeVedtak.tilDato
            else -> null
        }
        if (arenasaksnummer == null || frist == null) {
            logger.warn(
                "Hopper over kandidat fra arenaoppslag med ukjent saksnummerformat eller kvotetype. Saksnummer={}, kvotetype={}",
                saksnummer, kvotetype,
            )
            return null
        }
        return Unntaksvurderingskandidat(arenasaksnummer, gjeldendeVedtak.vedtakId, frist)
    }
}
private data class GjeldendeVedtakSvar(val vedtakId: Long, val tilDato: LocalDate)

private val logger = LoggerFactory.getLogger(ArenaoppslagGateway::class.java)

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
