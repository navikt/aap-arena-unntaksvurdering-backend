package no.nav.aap.unntaksvurdering.arenaoppslag

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.vurdering1112.Arenasaksnummer
import org.assertj.core.api.Assertions.assertThat
import java.time.LocalDate
import java.util.Date
import kotlin.test.BeforeTest
import kotlin.test.Test

class ArenaoppslagGatewayTest {
    private val m2mToken = SignedJWT(
        JWSHeader(JWSAlgorithm.HS256),
        JWTClaimsSet.Builder().expirationTime(Date(System.currentTimeMillis() + 60_000)).build(),
    ).apply { sign(MACSigner(ByteArray(32))) }.serialize()

    private val m2mTokenProvider = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = OidcToken(m2mToken)
    }

    @BeforeTest
    fun setup() {
        System.setProperty("INTEGRASJON_ARENAOPPSLAG_URL", "http://arenaoppslag")
        System.setProperty("INTEGRASJON_ARENAOPPSLAG_SCOPE", "api://arenaoppslag/.default")
    }

    @Test
    fun `fristen er ordinær maksdato for ORDINAER og til-dato for UNNTAK, og ukjente kandidater hoppes over`() =
        runBlocking<Unit> {
            val svar = """
                {"kandidater": [
                  {"saksnummer": "2023-30001", "kvotetype": "ORDINAER", "maxdatoOrdinaer": "2027-01-10",
                   "maxdatoUnntak": "2028-01-10",
                   "gjeldendeVedtak": {"vedtakId": 3000101, "statuskode": "IVERK", "fraDato": "2025-01-01", "tilDato": "2027-01-10"}},
                  {"saksnummer": "2022-30005", "kvotetype": "UNNTAK", "maxdatoOrdinaer": "2026-01-10",
                   "maxdatoUnntak": "2028-01-10",
                   "gjeldendeVedtak": {"vedtakId": 3000501, "statuskode": "IVERK", "fraDato": "2026-01-01", "tilDato": "2027-02-01"}},
                  {"saksnummer": "2022-30006", "kvotetype": "NY_TYPE", "maxdatoOrdinaer": "2026-01-10",
                   "maxdatoUnntak": null,
                   "gjeldendeVedtak": {"vedtakId": 3000601, "statuskode": "IVERK", "fraDato": "2026-01-01", "tilDato": "2027-02-01"}}
                ]}
            """.trimIndent()
            val gateway = ArenaoppslagGatewayImpl(
                HttpKlient.lag(MockEngine { request ->
                    assertThat(request.method).isEqualTo(HttpMethod.Get)
                    assertThat(request.url.toString()).isEqualTo("http://arenaoppslag/api/v1/unntaksvurderingskandidater")
                    assertThat(request.headers["Authorization"]).isEqualTo("Bearer $m2mToken")
                    respond(svar, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                }),
                tokenProvider = m2mTokenProvider,
                m2mTokenProvider = m2mTokenProvider,
            )

            assertThat(gateway.hentUnntaksvurderingskandidater()).containsExactly(
                Unntaksvurderingskandidat(sak("2023-30001"), 3000101, LocalDate.parse("2027-01-10")),
                Unntaksvurderingskandidat(sak("2022-30005"), 3000501, LocalDate.parse("2027-02-01")),
            )
        }

    private fun sak(saksnummer: String) = requireNotNull(Arenasaksnummer.fraString(saksnummer))

    @Test
    fun `feilsvar ved henting av kandidater gir exception uten svarteksten, som kan inneholde fødselsnummer`() =
        runBlocking<Unit> {
            val gateway = ArenaoppslagGatewayImpl(
                HttpKlient.lag(MockEngine {
                    respond("""{"melding":"Feil for person 12345678901"}""", HttpStatusCode.InternalServerError)
                }),
                tokenProvider = m2mTokenProvider,
                m2mTokenProvider = m2mTokenProvider,
            )

            val feil = runCatching { gateway.hentUnntaksvurderingskandidater() }.exceptionOrNull()

            assertThat(feil).isInstanceOf(IllegalStateException::class.java)
                .hasMessage("Uventet svar fra arenaoppslag: 500 Internal Server Error")
                .hasNoCause()
        }
}
