package no.nav.aap.unntaksvurdering.arkivering

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import java.util.Date
import kotlin.test.BeforeTest
import kotlin.test.Test

class DokarkivGatewayTest {
    private val token = OidcToken(
        SignedJWT(JWSHeader(JWSAlgorithm.HS256), JWTClaimsSet.Builder()
            .expirationTime(Date(System.currentTimeMillis() + 60_000)).build())
            .apply { sign(MACSigner(ByteArray(32))) }.serialize()
    )
    private val tokenProvider = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = token
    }
    private val json = headersOf("Content-Type", "application/json")

    private val request = OpprettJournalpostRequest(
        journalposttype = "NOTAT", tema = "AAP", tittel = "Tittel", journalfoerendeEnhet = "0315",
        eksternReferanseId = "ref", bruker = JournalpostBruker("12345678901", "FNR"),
        sak = JournalpostSak("FAGSAK", "1234567", "AO01"), dokumenter = emptyList(),
    )

    @BeforeTest
    fun setup() {
        System.setProperty("INTEGRASJON_DOKARKIV_URL", "http://dokarkiv")
        System.setProperty("INTEGRASJON_DOKARKIV_SCOPE", "api://dokarkiv/.default")
    }

    private fun gateway(status: HttpStatusCode, body: String) = DokarkivGatewayImpl(
        HttpKlient.lag(MockEngine { respond(body, status, json) }), tokenProvider,
    )

    @Test
    fun `409 fra Joark regnes som allerede journalført`() = runBlocking<Unit> {
        val respons = gateway(HttpStatusCode.Conflict, """{"journalpostId":"42","journalpostferdigstilt":true}""")
            .opprettJournalpost(request, token)
        assertThat(respons).isEqualTo(OpprettJournalpostRespons("42", journalpostferdigstilt = true, duplikat = true))
    }

    @Test
    fun `andre feil fra Joark stopper journalføringen`() = runBlocking<Unit> {
        assertThatThrownBy {
            runBlocking { gateway(HttpStatusCode.Forbidden, "{}").opprettJournalpost(request, token) }
        }.isInstanceOf(IllegalStateException::class.java)
    }
}
