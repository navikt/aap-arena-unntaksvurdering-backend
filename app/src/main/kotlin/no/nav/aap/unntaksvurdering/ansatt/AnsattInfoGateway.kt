package no.nav.aap.unntaksvurdering.ansatt

import com.github.benmanes.caffeine.cache.Caffeine
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import no.nav.aap.komponenter.config.requiredConfigForKey
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureM2MTokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.Metrics
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.LocalDate

data class AnsattNavnOgEnhet(val navn: String, val enhetsnavn: String?, val enhetsnummer: String? = null)

interface AnsattInfoGateway : AutoCloseable {
    /**
     * Navn fra NOM og navnet på enheten den ansatte har daglig oppfølging i, fra Norg2. `null` når den ansatte ikke
     * finnes eller oppslaget feiler, så visningen kan falle tilbake til ident.
     */
    suspend fun hentNavnOgEnhet(navIdent: String): AnsattNavnOgEnhet?
}

/**
 * NOM kalles med M2M-token, som i behandlingsflyt. Norg2 er åpent internt og trenger ikke token.
 */
class AnsattInfoGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureM2MTokenProvider,
) : AnsattInfoGateway {
    private val nomUrl by lazy { requiredConfigForKey("INTEGRASJON_NOM_URL") }
    private val nomScope by lazy { requiredConfigForKey("INTEGRASJON_NOM_SCOPE") }
    private val norgUrl by lazy { requiredConfigForKey("INTEGRASJON_NORG_URL").trimEnd('/') }

    override suspend fun hentNavnOgEnhet(navIdent: String): AnsattNavnOgEnhet? {
        cache.getIfPresent(navIdent)?.let { return it }

        return try {
            val ressurs = hentRessurs(navIdent) ?: return null
            val enhetsnummer = ressurs.orgTilknytning
                .singleOrNull { it.erDagligOppfolging && it.erAktiv() }
                ?.orgEnhet?.remedyEnhetId
            AnsattNavnOgEnhet(ressurs.visningsnavn, enhetsnummer?.let { hentEnhetsnavn(it) }, enhetsnummer)
                .also { cache.put(navIdent, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Navn og enhet er bare til visning, så vi svarer heller uten enn å feile hele kallet
            logger.info("Kunne ikke hente navn og enhet for ansatt", e)
            null
        }
    }

    private suspend fun hentRessurs(navIdent: String): NomRessurs? {
        val token = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(nomScope, null)) { "Mottok ikke M2M-token for NOM" }
        }
        val respons: NomRespons = httpClient.post(nomUrl) {
            bearerAuth(token.token())
            contentType(ContentType.Application.Json)
            setBody(NomRequest(RESSURS_QUERY, mapOf("navIdent" to navIdent)))
        }.body()
        return respons.data?.ressurs
    }

    private suspend fun hentEnhetsnavn(enhetsnummer: String): String =
        httpClient.get("$norgUrl/norg2/api/v1/enhet/$enhetsnummer") {
            accept(ContentType.Application.Json)
        }.body<NorgEnhet>().navn

    override fun close() = httpClient.close()

    private companion object {
        val logger = LoggerFactory.getLogger(AnsattInfoGatewayImpl::class.java)

        val cache = Caffeine.newBuilder()
            .maximumSize(1_000)
            .expireAfterWrite(Duration.ofHours(1))
            .recordStats()
            .build<String, AnsattNavnOgEnhet>()

        init {
            CaffeineCacheMetrics.monitor(Metrics.prometheus, cache, "ansatt_navn_og_enhet")
        }

        val RESSURS_QUERY = """
            query(${'$'}navIdent: String!) {
                ressurs(where: {navident: ${'$'}navIdent}) {
                    visningsnavn
                    orgTilknytning {
                        orgEnhet { remedyEnhetId }
                        erDagligOppfolging
                        gyldigFom
                        gyldigTom
                    }
                }
            }
        """.trimIndent()
    }
}

private data class NomRequest(val query: String, val variables: Map<String, String>)
private data class NomRespons(val data: NomData?)
private data class NomData(val ressurs: NomRessurs?)
private data class NomRessurs(val visningsnavn: String, val orgTilknytning: List<OrgTilknytning>)
private data class OrgTilknytning(
    val orgEnhet: OrgEnhet,
    val erDagligOppfolging: Boolean,
    val gyldigFom: LocalDate,
    val gyldigTom: LocalDate?,
) {
    fun erAktiv(): Boolean {
        val iDag = LocalDate.now()
        return gyldigFom <= iDag && (gyldigTom == null || gyldigTom >= iDag)
    }
}

private data class OrgEnhet(val remedyEnhetId: String?)
private data class NorgEnhet(val navn: String)
