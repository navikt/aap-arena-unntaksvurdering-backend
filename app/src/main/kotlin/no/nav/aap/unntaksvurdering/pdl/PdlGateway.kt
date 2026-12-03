package no.nav.aap.unntaksvurdering.pdl

import com.github.benmanes.caffeine.cache.Caffeine
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import no.nav.aap.komponenter.config.requiredConfigForKey
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureM2MTokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.MdcKeys
import no.nav.aap.unntaksvurdering.Metrics
import no.nav.aap.unntaksvurdering.Personident
import org.slf4j.MDC
import java.time.Duration
import java.util.UUID

interface PdlGateway : AutoCloseable {
    /**
     * Alle folkeregisteridenter personen har eller har hatt, inkludert [personident].
     */
    suspend fun hentAlleIdenter(personident: Personident): List<Personident>
}

// Fra behandlingskatalogen for AAP. PDL krever den for å vite hvilket formål oppslaget har.
private const val BEHANDLINGSNUMMER = "B287"

/**
 * Bruker M2M-token, som arenaoppslag og behandlingsflyt. Tilgangen til personen er allerede sjekket mot
 * aap-tilgang før vi slår opp identer, og et OBO-token mot PDL krever egne AD-roller hos saksbehandler.
 */
class PdlGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureM2MTokenProvider,
) : PdlGateway {
    private val url by lazy { requiredConfigForKey("INTEGRASJON_PDL_URL").trimEnd('/') + "/graphql" }
    private val scope by lazy { requiredConfigForKey("INTEGRASJON_PDL_SCOPE") }

    override suspend fun hentAlleIdenter(personident: Personident): List<Personident> {
        cache.getIfPresent(personident.verdi)?.let { return it }

        val token = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(scope, null)) { "Mottok ikke M2M-token for PDL" }
        }
        val respons: GraphQLRespons = httpClient.post(url) {
            bearerAuth(token.token())
            header("Behandlingsnummer", BEHANDLINGSNUMMER)
            header("Nav-Call-Id", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            contentType(ContentType.Application.Json)
            setBody(GraphQLRequest(IDENT_QUERY, mapOf("ident" to personident.verdi)))
        }.body()

        val feil = respons.errors.orEmpty()
        // not_found betyr at PDL ikke kjenner identen (f.eks. syntetiske personer i dev). Da bruker vi bare den vi fikk.
        if (feil.isNotEmpty() && feil.none { it.extensions?.code == "not_found" }) {
            error("Feil fra PDL: ${feil.map { it.extensions?.code }}")
        }

        val identer = respons.data?.hentIdenter?.identer.orEmpty()
            .filter { it.gruppe == "FOLKEREGISTERIDENT" }
            .mapNotNull { Personident.fraString(it.ident) }

        return (listOf(personident) + identer).distinct()
            .also { cache.put(personident.verdi, it) }
    }

    override fun close() = httpClient.close()

    private companion object {
        val cache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(15))
            .recordStats()
            .build<String, List<Personident>>()

        init {
            CaffeineCacheMetrics.monitor(Metrics.prometheus, cache, "pdl_identer")
        }

        val IDENT_QUERY = """
            query(${'$'}ident: ID!) {
                hentIdenter(ident: ${'$'}ident, historikk: true) {
                    identer { ident, historisk, gruppe }
                }
            }
        """.trimIndent()
    }
}

private data class GraphQLRequest(val query: String, val variables: Map<String, String>)
private data class GraphQLRespons(val data: PdlData?, val errors: List<GraphQLFeil>?)
private data class GraphQLFeil(val message: String?, val extensions: GraphQLFeilExtensions?)
private data class GraphQLFeilExtensions(val code: String?)
private data class PdlData(val hentIdenter: PdlIdenter?)
private data class PdlIdenter(val identer: List<PdlIdent>)
private data class PdlIdent(val ident: String, val historisk: Boolean, val gruppe: String)
