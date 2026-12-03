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

data class Navn(val fornavn: String, val mellomnavn: String?, val etternavn: String) {
    val fulltNavn: String get() = listOfNotNull(fornavn, mellomnavn, etternavn).joinToString(" ")
}

interface PdlGateway : AutoCloseable {
    /**
     * Alle folkeregisteridenter personen har eller har hatt, inkludert [personident].
     */
    suspend fun hentAlleIdenter(personident: Personident): List<Personident>

    /**
     * Gjeldende navn fra Folkeregisteret, eller `null` hvis PDL ikke kjenner personen.
     */
    suspend fun hentNavn(personident: Personident): Navn?
}

// Fra behandlingskatalogen for AAP. PDL krever den for å vite hvilket formål oppslaget har.
private const val BEHANDLINGSNUMMER = "B287"

/**
 * Bruker M2M-token, som arenaoppslag og behandlingsflyt. Tilgangen til personen er allerede sjekket mot
 * aap-tilgang før vi slår opp i PDL, og et OBO-token mot PDL krever egne AD-roller hos saksbehandler.
 */
class PdlGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureM2MTokenProvider,
) : PdlGateway {
    private val url by lazy { requiredConfigForKey("INTEGRASJON_PDL_URL").trimEnd('/') + "/graphql" }
    private val scope by lazy { requiredConfigForKey("INTEGRASJON_PDL_SCOPE") }

    override suspend fun hentAlleIdenter(personident: Personident): List<Personident> {
        identCache.getIfPresent(personident.verdi)?.let { return it }

        val data = query(IDENT_QUERY, personident)
        val identer = data?.hentIdenter?.identer.orEmpty()
            .filter { it.gruppe == "FOLKEREGISTERIDENT" }
            .mapNotNull { Personident.fraString(it.ident) }

        return (listOf(personident) + identer).distinct()
            .also { identCache.put(personident.verdi, it) }
    }

    override suspend fun hentNavn(personident: Personident): Navn? {
        navnCache.getIfPresent(personident.verdi)?.let { return it }

        // PDL kan ha flere navn (historikk/master); vi tar det første, som er gjeldende
        val navn = query(NAVN_QUERY, personident)?.hentPerson?.navn?.firstOrNull()
            ?.let { Navn(it.fornavn, it.mellomnavn, it.etternavn) }

        return navn?.also { navnCache.put(personident.verdi, it) }
    }

    /**
     * Kjører en GraphQL-spørring. `not_found` betyr at PDL ikke kjenner identen (f.eks. syntetiske personer i dev),
     * og gir `null`-data i stedet for feil.
     */
    private suspend fun query(query: String, personident: Personident): PdlData? {
        val token = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(scope, null)) { "Mottok ikke M2M-token for PDL" }
        }
        val respons: GraphQLRespons = httpClient.post(url) {
            bearerAuth(token.token())
            header("Behandlingsnummer", BEHANDLINGSNUMMER)
            header("Nav-Call-Id", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            contentType(ContentType.Application.Json)
            setBody(GraphQLRequest(query, mapOf("ident" to personident.verdi)))
        }.body()

        val feil = respons.errors.orEmpty()
        if (feil.isNotEmpty() && feil.none { it.extensions?.code == "not_found" }) {
            error("Feil fra PDL: ${feil.map { it.extensions?.code }}")
        }
        return respons.data
    }

    override fun close() = httpClient.close()

    private companion object {
        val identCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(15))
            .recordStats()
            .build<String, List<Personident>>()

        val navnCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(15))
            .recordStats()
            .build<String, Navn>()

        init {
            CaffeineCacheMetrics.monitor(Metrics.prometheus, identCache, "pdl_identer")
            CaffeineCacheMetrics.monitor(Metrics.prometheus, navnCache, "pdl_navn")
        }

        val IDENT_QUERY = """
            query(${'$'}ident: ID!) {
                hentIdenter(ident: ${'$'}ident, historikk: true) {
                    identer { ident, historisk, gruppe }
                }
            }
        """.trimIndent()

        val NAVN_QUERY = """
            query(${'$'}ident: ID!) {
                hentPerson(ident: ${'$'}ident) {
                    navn { fornavn, mellomnavn, etternavn }
                }
            }
        """.trimIndent()
    }
}

private data class GraphQLRequest(val query: String, val variables: Map<String, String>)
private data class GraphQLRespons(val data: PdlData?, val errors: List<GraphQLFeil>?)
private data class GraphQLFeil(val message: String?, val extensions: GraphQLFeilExtensions?)
private data class GraphQLFeilExtensions(val code: String?)
private data class PdlData(val hentIdenter: PdlIdenter? = null, val hentPerson: PdlPerson? = null)
private data class PdlIdenter(val identer: List<PdlIdent>)
private data class PdlIdent(val ident: String, val historisk: Boolean, val gruppe: String)
private data class PdlPerson(val navn: List<PdlNavn>)
private data class PdlNavn(val fornavn: String, val mellomnavn: String?, val etternavn: String)
