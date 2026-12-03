package no.nav.aap.unntaksvurdering.tilgang

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import no.nav.aap.komponenter.config.requiredConfigForKey
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureOBOTokenProvider
import no.nav.aap.tilgang.PersonTilgangRequest
import no.nav.aap.tilgang.Rolle
import no.nav.aap.tilgang.TilgangResponse
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.MdcKeys
import no.nav.aap.unntaksvurdering.Personident
import org.slf4j.MDC
import java.util.UUID

interface TilgangGateway : AutoCloseable {
    suspend fun harTilgangTilPerson(personident: Personident, token: OidcToken): Boolean

    /**
     * Saksbehandlers roller, slik aap-tilgang utleder dem fra AD-gruppene i tokenet.
     */
    suspend fun hentRoller(token: OidcToken): Set<Rolle>
}

/**
 * Tilgang til person: /tilgang/person. Uten operasjon i requesten spør aap-tilgang kun Tilgangsmaskinen,
 * ingen Kelvin-spesifikke rolleregler.
 *
 * Roller: /roller. aap-tilgang eier koblingen mellom AD-grupper og [Rolle], slik som for behandlingsflyt.
 */
class TilgangGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureOBOTokenProvider,
) : TilgangGateway {
    private val baseUrl by lazy { requiredConfigForKey("INTEGRASJON_TILGANG_URL").trimEnd('/') }
    private val scope by lazy { requiredConfigForKey("INTEGRASJON_TILGANG_SCOPE") }

    override suspend fun harTilgangTilPerson(personident: Personident, token: OidcToken): Boolean {
        val oboToken = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(scope, token)) { "Mottok ikke OBO-token for aap-tilgang" }
        }
        val response: TilgangResponse = httpClient.post("$baseUrl/tilgang/person") {
            bearerAuth(oboToken.token())
            header("Nav-CallId", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
            contentType(ContentType.Application.Json)
            setBody(PersonTilgangRequest(personIdent = personident.verdi))
        }.body()
        return response.tilgang
    }

    override suspend fun hentRoller(token: OidcToken): Set<Rolle> {
        val oboToken = runInterruptible(Dispatchers.IO) {
            requireNotNull(tokenProvider.getToken(scope, token)) { "Mottok ikke OBO-token for aap-tilgang" }
        }
        val roller: List<Rolle> = httpClient.get("$baseUrl/roller") {
            bearerAuth(oboToken.token())
            header("Nav-CallId", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
        }.body()
        return roller.toSet()
    }

    override fun close() = httpClient.close()
}
