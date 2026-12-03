package no.nav.aap.unntaksvurdering

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.jackson.jackson
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import no.nav.aap.arenaoppslag.kontrakt.apiv1.HarHistorikkResponse
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import java.util.Date
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test

class AppTest {
    private val fnrMedTilgang = "12345678901"
    private val fnrUtenTilgang = "10987654321"
    private val tidligereFnr = "11111111111"

    private val tilgangGateway = object : TilgangGateway {
        override suspend fun harTilgangTilPerson(personident: Personident, token: OidcToken) =
            personident.verdi in setOf(fnrMedTilgang, tidligereFnr)

        override fun close() {}
    }

    private val arenaoppslagGateway = object : ArenaoppslagGateway {
        override suspend fun harHistorikk(personident: Personident, token: OidcToken) = HarHistorikkResponse.ja
        override fun close() {}
    }

    private val pdlGateway = object : PdlGateway {
        override suspend fun hentAlleIdenter(personident: Personident) =
            if (personident.verdi == fnrMedTilgang) listOf(personident, Personident.fraString(tidligereFnr)!!)
            else listOf(personident)

        override fun close() {}
    }

    private val texasKlient = HttpClient(MockEngine {
        respond("""{"active":true}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    }) {
        install(ContentNegotiation) { jackson() }
    }

    @BeforeTest
    fun setup() {
        System.setProperty("nais.token.introspection.endpoint", "http://texas/introspect")
    }

    private fun testApp(test: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        val dataSource = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
        }
        application { server(dataSource, arenaoppslagGateway, tilgangGateway, pdlGateway, texasKlient) }
        val client = createClient { install(ContentNegotiation) { jackson() } }
        test(client)
    }

    @Test
    fun `lagrer og henter notat når saksbehandler har tilgang`() = testApp { client ->
        val lagre = client.post("/api/notat") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to fnrMedTilgang, "tekst" to "Et notat"))
        }
        assertThat(lagre.status).isEqualTo(HttpStatusCode.Created)

        val hent = client.post("/api/notat/hent") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to fnrMedTilgang))
        }
        assertThat(hent.status).isEqualTo(HttpStatusCode.OK)
        assertThat(hent.bodyAsText()).contains("Et notat").contains("Z999999")
    }

    @Test
    fun `finner notat lagret på tidligere fødselsnummer`() = testApp { client ->
        client.post("/api/notat") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to tidligereFnr, "tekst" to "Lagret på gammelt nummer"))
        }

        val hent = client.post("/api/notat/hent") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to fnrMedTilgang))
        }
        assertThat(hent.bodyAsText()).contains("Lagret på gammelt nummer")
    }

    @Test
    fun `gir 403 når aap-tilgang avviser`() = testApp { client ->
        val respons = client.post("/api/notat/hent") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to fnrUtenTilgang))
        }
        assertThat(respons.status).isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `gir 401 uten token`() = testApp { client ->
        val respons = client.post("/api/notat/hent") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to fnrMedTilgang))
        }
        assertThat(respons.status).isEqualTo(HttpStatusCode.Unauthorized)
    }

    @Test
    fun `gir 400 ved ugyldig personident`() = testApp { client ->
        val respons = client.post("/api/notat/hent") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to "123"))
        }
        assertThat(respons.status).isEqualTo(HttpStatusCode.BadRequest)
    }

    @Test
    fun `henter historikk fra arenaoppslag`() = testApp { client ->
        val respons = client.post("/api/arena/historikk") {
            bearerAuth(saksbehandlerToken())
            contentType(ContentType.Application.Json)
            setBody(mapOf("personident" to fnrMedTilgang))
        }
        assertThat(respons.status).isEqualTo(HttpStatusCode.OK)
        assertThat(respons.bodyAsText()).contains("\"harHistorikk\":true")
    }

    private fun saksbehandlerToken(): String {
        val claims = JWTClaimsSet.Builder()
            .subject("saksbehandler")
            .claim("oid", "en-annen-oid")
            .claim("NAVident", "Z999999")
            .expirationTime(Date(System.currentTimeMillis() + 60_000))
            .build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
            .apply { sign(MACSigner(ByteArray(32))) }
            .serialize()
    }
}
