package no.nav.aap.unntaksvurdering.oppgave

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import org.assertj.core.api.Assertions.assertThat
import java.time.LocalDateTime
import java.util.Date
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test

class OppgaveGatewayTest {
    private val token = SignedJWT(
        JWSHeader(JWSAlgorithm.HS256),
        JWTClaimsSet.Builder().expirationTime(Date(System.currentTimeMillis() + 60_000)).build(),
    ).apply { sign(MACSigner(ByteArray(32))) }.serialize()

    private val tokenProvider = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = OidcToken(token)
    }

    @BeforeTest
    fun setup() {
        System.setProperty("INTEGRASJON_OPPGAVE_URL", "http://oppgave")
        System.setProperty("INTEGRASJON_OPPGAVE_SCOPE", "api://oppgave/.default")
    }

    @Test
    fun `sender hendelsen som JSON til endepunktet for 11-12-oppgaver`() = runBlocking<Unit> {
        var body: String? = null
        val gateway = OppgaveGatewayImpl(
            HttpKlient.lag(MockEngine { request ->
                assertThat(request.method).isEqualTo(HttpMethod.Post)
                assertThat(request.url.toString()).isEqualTo("http://oppgave/oppdater-arena-1112-oppgaver")
                assertThat(request.headers["Authorization"]).isEqualTo("Bearer $token")
                body = request.body.toByteArray().decodeToString()
                respond("", HttpStatusCode.OK)
            }),
            tokenProvider,
        )

        gateway.oppdater(
            Vurdering1112OppdatertHendelse(
                referanse = UUID.fromString("00000000-0000-0000-0000-000000000001"),
                arenasaksnummer = "2024-1",
                personIdent = "12345678901",
                opprettetTidspunkt = LocalDateTime.of(2026, 12, 1, 10, 0),
                status = Vurdering1112Oppgavestatus.SENDT_TILBAKE,
                sendtTilBeslutningAv = "Z111111",
                sendtTilBeslutningTidspunkt = LocalDateTime.of(2026, 12, 2, 10, 0),
                retur = Vurdering1112Retur("Z222222", "Mangler kilder", LocalDateTime.of(2026, 12, 3, 10, 0)),
                vurdertAv = listOf("Z111111"),
            )
        )

        assertThat(body)
            .contains("\"status\":\"SENDT_TILBAKE\"")
            .contains("\"opprettetTidspunkt\":\"2026-12-01T10:00:00\"")
            .contains("\"retur\":{\"beslutter\":\"Z222222\",\"begrunnelse\":\"Mangler kilder\",\"tidspunkt\":\"2026-12-03T10:00:00\"}")
            .contains("\"vurdertAv\":[\"Z111111\"]")
    }

    @Test
    fun `feilsvar fra oppgave gir OppgaveIkkeOppdatertException uten svarteksten, som kan inneholde fødselsnummer`() =
        runBlocking<Unit> {
            val svartekst = """{"message":"Ugyldig hendelse for personIdent 12345678901"}"""
            val gateway = OppgaveGatewayImpl(
                HttpKlient.lag(MockEngine { respond(svartekst, HttpStatusCode.BadRequest) }),
                tokenProvider,
            )
            val hendelse = Vurdering1112OppdatertHendelse(
                referanse = UUID.randomUUID(),
                arenasaksnummer = "2024-1",
                personIdent = "12345678901",
                opprettetTidspunkt = LocalDateTime.now(),
                status = Vurdering1112Oppgavestatus.ÅPEN,
            )

            val feil = runCatching { gateway.oppdater(hendelse) }.exceptionOrNull()

            assertThat(feil).isInstanceOf(OppgaveIkkeOppdatertException::class.java)
                .hasMessage("aap-oppgave svarte 400")
                .hasNoCause()
        }
}
