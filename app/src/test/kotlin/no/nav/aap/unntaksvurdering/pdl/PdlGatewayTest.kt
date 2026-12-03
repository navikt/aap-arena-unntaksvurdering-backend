package no.nav.aap.unntaksvurdering.pdl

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
import no.nav.aap.unntaksvurdering.Personident
import org.assertj.core.api.Assertions.assertThat
import java.util.Date
import kotlin.test.BeforeTest
import kotlin.test.Test

class PdlGatewayTest {
    private val tokenProvider = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = OidcToken(
            SignedJWT(JWSHeader(JWSAlgorithm.HS256), JWTClaimsSet.Builder()
                .expirationTime(Date(System.currentTimeMillis() + 60_000)).build())
                .apply { sign(MACSigner(ByteArray(32))) }.serialize()
        )
    }

    @BeforeTest
    fun setup() {
        System.setProperty("INTEGRASJON_PDL_URL", "http://pdl")
        System.setProperty("INTEGRASJON_PDL_SCOPE", "api://pdl/.default")
    }

    private fun gateway(svar: String) = PdlGatewayImpl(
        HttpKlient.lag(MockEngine { request ->
            assertThat(request.url.toString()).isEqualTo("http://pdl/graphql")
            assertThat(request.headers["Behandlingsnummer"]).isEqualTo("B287")
            respond(svar, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }),
        tokenProvider,
    )

    @Test
    fun `returnerer gjeldende og historiske folkeregisteridenter`() = runBlocking<Unit> {
        val oppgitt = Personident.fraString("22222222221")!!
        val svar = """
            {"data":{"hentIdenter":{"identer":[
              {"ident":"22222222221","historisk":false,"gruppe":"FOLKEREGISTERIDENT"},
              {"ident":"22222222222","historisk":true,"gruppe":"FOLKEREGISTERIDENT"},
              {"ident":"1234567890123","historisk":false,"gruppe":"AKTORID"}
            ]}}}
        """.trimIndent()

        val identer = gateway(svar).hentAlleIdenter(oppgitt)

        assertThat(identer.map { it.verdi }).containsExactly("22222222221", "22222222222")
    }

    @Test
    fun `henter gjeldende navn, og null når PDL ikke kjenner personen`() = runBlocking<Unit> {
        val oppgitt = Personident.fraString("44444444441")!!
        val medNavn = """
            {"data":{"hentPerson":{"navn":[{"fornavn":"Kari","mellomnavn":null,"etternavn":"Nordmann"}]}}}
        """.trimIndent()
        assertThat(gateway(medNavn).hentNavn(oppgitt)?.fulltNavn).isEqualTo("Kari Nordmann")

        val ukjent = """{"data":{"hentPerson":null},"errors":[{"message":"Fant ikke person","extensions":{"code":"not_found"}}]}"""
        assertThat(gateway(ukjent).hentNavn(Personident.fraString("55555555551")!!)).isNull()
    }

    @Test
    fun `returnerer oppgitt ident når PDL ikke kjenner personen`() = runBlocking<Unit> {
        val oppgitt = Personident.fraString("33333333331")!!
        val svar = """{"data":{"hentIdenter":null},"errors":[{"message":"Fant ikke person","extensions":{"code":"not_found"}}]}"""

        val identer = gateway(svar).hentAlleIdenter(oppgitt)

        assertThat(identer).containsExactly(oppgitt)
    }
}
