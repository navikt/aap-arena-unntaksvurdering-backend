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
import io.ktor.client.request.get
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
import no.nav.aap.tilgang.Rolle
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.pdl.Navn
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.vurdering1112.Arenasaksnummer
import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import java.util.Date
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test

class AppTest {
    private val fnrMedTilgang = "12345678901"
    private val fnrUtenTilgang = "10987654321"
    private val sakMedTilgang = "2024-1"
    private val sakUtenTilgang = "2024-2"
    private val trigger = "dev-gcp:aap:trigger"

    private val tilgangGateway = object : TilgangGateway {
        override suspend fun harTilgangTilPerson(personident: Personident, token: OidcToken) =
            personident.verdi == fnrMedTilgang

        // Z111111 er veileder og har også beslutterrollen, så fire øyne kan testes for seg
        override suspend fun hentRoller(token: OidcToken) = when (token.navIdent()) {
            "Z111111" -> setOf(Rolle.SAKSBEHANDLER_OPPFOLGING, Rolle.BESLUTTER)
            "Z222222" -> setOf(Rolle.BESLUTTER)
            else -> emptySet()
        }

        override fun close() {}
    }

    private val arenaoppslagGateway = object : ArenaoppslagGateway {
        override suspend fun harHistorikk(personident: Personident, token: OidcToken) = HarHistorikkResponse.ja

        override suspend fun hentPersonidentForSak(arenasaksnummer: Arenasaksnummer) = when (arenasaksnummer.verdi) {
            sakMedTilgang -> Personident.fraString(fnrMedTilgang)
            sakUtenTilgang -> Personident.fraString(fnrUtenTilgang)
            else -> null
        }

        override fun close() {}
    }

    private val pdlGateway = object : PdlGateway {
        override suspend fun hentAlleIdenter(personident: Personident) = listOf(personident)
        override suspend fun hentNavn(personident: Personident) = Navn("Ola", null, "Nordmann")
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
        System.setProperty("TILLATTE_TRIGGERE", trigger)
    }

    private fun testApp(test: suspend ApplicationTestBuilder.(HttpClient, DataSource) -> Unit) = testApplication {
        val dataSource = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
        }
        application { server(dataSource, arenaoppslagGateway, tilgangGateway, pdlGateway, texasKlient) }
        val client = createClient { install(ContentNegotiation) { jackson() } }
        test(client, dataSource)
    }

    @Test
    fun `opprett er idempotent og gir automatisk relevansvurdering JA fra Kelvin`() = testApp { client, _ ->
        assertThat(client.opprett(sakMedTilgang).status).isEqualTo(HttpStatusCode.Created)
        assertThat(client.opprett(sakMedTilgang).status).isEqualTo(HttpStatusCode.OK)

        val relevans = client.get("/api/11-12/$sakMedTilgang/relevans") { bearerAuth(saksbehandlerToken()) }
        assertThat(relevans.bodyAsText()).contains("\"relevans\":\"JA\"").contains("\"vurdertAv\":\"Kelvin\"")
    }

    @Test
    fun `saken viser fødselsnummer og navn til saksbehandler, men ikke til triggeren`() = testApp { client, _ ->
        val tilTrigger = client.opprett(sakMedTilgang).bodyAsText()
        assertThat(tilTrigger).contains("\"person\":null").doesNotContain(fnrMedTilgang)

        val tilSaksbehandler = client.hentSak(sakMedTilgang).bodyAsText()
        assertThat(tilSaksbehandler).contains("\"fødselsnummer\":\"$fnrMedTilgang\"").contains("\"navn\":\"Ola Nordmann\"")
    }

    @Test
    fun `opprett gir 404 når saken ikke finnes i Arena`() = testApp { client, _ ->
        assertThat(client.opprett("2024-999").status).isEqualTo(HttpStatusCode.NotFound)
    }

    @Test
    fun `opprett avviser saksbehandlertoken og M2M-token fra app som ikke er på listen`() = testApp { client, _ ->
        val medSaksbehandler = client.post("/api/11-12/$sakMedTilgang/opprett") { bearerAuth(saksbehandlerToken()) }
        assertThat(medSaksbehandler.status).isEqualTo(HttpStatusCode.Forbidden)

        val fraUkjentApp = client.post("/api/11-12/$sakMedTilgang/opprett") { bearerAuth(m2mToken("dev-gcp:aap:ukjent")) }
        assertThat(fraUkjentApp.status).isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `ny vurdering gjør den forrige inaktiv uten å slette den`() = testApp { client, dataSource ->
        client.opprett(sakMedTilgang)
        val lagre = client.post("/api/11-12/$sakMedTilgang/relevans") {
            bearerAuth(saksbehandlerToken("Z111111"))
            contentType(ContentType.Application.Json)
            setBody(mapOf("relevans" to "NEI_TILBAKE_I_ARBEID", "begrunnelse" to "Er tilbake i jobb"))
        }
        assertThat(lagre.status).isEqualTo(HttpStatusCode.Created)

        val relevans = client.get("/api/11-12/$sakMedTilgang/relevans") { bearerAuth(saksbehandlerToken()) }
        assertThat(relevans.bodyAsText()).contains("NEI_TILBAKE_I_ARBEID").contains("Z111111")

        assertThat(dataSource.tell("SELECT COUNT(*) FROM relevans_vurdering")).isEqualTo(2)
        assertThat(dataSource.tell("SELECT COUNT(*) FROM relevans_grunnlag WHERE aktiv")).isEqualTo(1)
    }

    @Test
    fun `vilkårsvurdering krever sluttdato bare når brukeren deltar på opplæringstiltak`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)

        val utenSluttdato = client.lagreVilkår(sakMedTilgang, "Z111111", deltar = true, sluttdato = null)
        assertThat(utenSluttdato.status).isEqualTo(HttpStatusCode.BadRequest)

        val medSluttdato = client.lagreVilkår(sakMedTilgang, "Z111111", deltar = true, sluttdato = "2027-06-30")
        assertThat(medSluttdato.status).isEqualTo(HttpStatusCode.Created)
    }

    @Test
    fun `spørsmålene om arbeidsevne og om å komme i arbeid hører til hvert sitt svar på om brukeren er i arbeid`() =
        testApp { client, _ ->
            client.opprett(sakMedTilgang)
            // erIArbeid, erNærVedÅØkeArbeidsevnen, erNærVedÅKommeIArbeid -> forventet status
            val tilfeller = listOf(
                Triple(true, null, null) to HttpStatusCode.BadRequest,
                Triple(true, true, false) to HttpStatusCode.BadRequest,
                Triple(false, null, null) to HttpStatusCode.BadRequest,
                Triple(false, false, true) to HttpStatusCode.BadRequest,
                Triple(false, null, false) to HttpStatusCode.Created,
            )
            tilfeller.forEach { (svar, forventet) ->
                val respons = client.post("/api/11-12/$sakMedTilgang/vilkar") {
                    bearerAuth(saksbehandlerToken("Z111111"))
                    contentType(ContentType.Application.Json)
                    setBody(vilkårBody(erIArbeid = svar.first, økeArbeidsevne = svar.second, kommeIArbeid = svar.third))
                }
                assertThat(respons.status).describedAs("$svar").isEqualTo(forventet)
            }

            val lagret = client.get("/api/11-12/$sakMedTilgang/vilkar") { bearerAuth(saksbehandlerToken()) }.bodyAsText()
            assertThat(lagret).contains("\"erNærVedÅØkeArbeidsevnen\":null").contains("\"erNærVedÅKommeIArbeid\":false")
        }

    @Test
    fun `beslutter kan ikke beslutte egen vurdering, men en annen kan`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)
        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)

        assertThat(client.beslutt(sakMedTilgang, "Z111111", "GODKJENT").status).isEqualTo(HttpStatusCode.Forbidden)
        assertThat(client.beslutt(sakMedTilgang, "Z222222", "GODKJENT").status).isEqualTo(HttpStatusCode.OK)

        assertThat(client.hentSak(sakMedTilgang).bodyAsText()).contains("\"status\":\"BESLUTTET\"")
        val vilkår = client.get("/api/11-12/$sakMedTilgang/vilkar") { bearerAuth(saksbehandlerToken()) }
        assertThat(vilkår.bodyAsText()).contains("\"besluttetAv\":\"Z222222\"")
    }

    @Test
    fun `saksbehandler uten veilederrollen kan ikke lagre vurderinger`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)

        assertThat(client.lagreRelevans(sakMedTilgang, "Z222222").status).isEqualTo(HttpStatusCode.Forbidden)
        assertThat(client.lagreVilkår(sakMedTilgang, "Z222222", deltar = false, sluttdato = null).status)
            .isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `saksbehandler uten beslutterrollen kan ikke beslutte`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)
        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)

        assertThat(client.beslutt(sakMedTilgang, "Z333333", "GODKJENT").status).isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `kan bare beslutte når saken er til beslutning`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)
        assertThat(client.beslutt(sakMedTilgang, "Z222222", "GODKJENT").status).isEqualTo(HttpStatusCode.Conflict)

        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)
        client.beslutt(sakMedTilgang, "Z222222", "GODKJENT")
        assertThat(client.beslutt(sakMedTilgang, "Z222222", "GODKJENT").status).isEqualTo(HttpStatusCode.Conflict)
    }

    @Test
    fun `vurderingene er låst hos beslutter og etter beslutning`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)
        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)

        assertThat(client.lagreRelevans(sakMedTilgang, "Z111111").status).isEqualTo(HttpStatusCode.Conflict)
        assertThat(client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null).status)
            .isEqualTo(HttpStatusCode.Conflict)

        client.beslutt(sakMedTilgang, "Z222222", "GODKJENT")
        assertThat(client.lagreRelevans(sakMedTilgang, "Z111111").status).isEqualTo(HttpStatusCode.Conflict)
    }

    @Test
    fun `beslutter sender tilbake med kommentar, og veileder må sende ny vilkårsvurdering`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)
        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)

        val utenKommentar = client.beslutt(sakMedTilgang, "Z222222", "SENDT_TILBAKE", kommentar = " ")
        assertThat(utenKommentar.status).isEqualTo(HttpStatusCode.BadRequest)

        val sendtTilbake = client.beslutt(sakMedTilgang, "Z222222", "SENDT_TILBAKE", kommentar = "Mangler kilder")
        assertThat(sendtTilbake.status).isEqualTo(HttpStatusCode.OK)

        val hosVeileder = client.hentSak(sakMedTilgang, "Z111111").bodyAsText()
        assertThat(hosVeileder).contains("\"status\":\"SENDT_TILBAKE\"").contains("\"kanVurdere\":true")
            .contains("Mangler kilder")
        assertThat(client.beslutt(sakMedTilgang, "Z222222", "GODKJENT").status).isEqualTo(HttpStatusCode.Conflict)

        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)
        // Den nye vurderingen er ikke sendt tilbake: kommentaren gjelder den forrige, og saken er låst hos beslutter
        val hosBeslutterIgjen = client.hentSak(sakMedTilgang, "Z111111").bodyAsText()
        assertThat(hosBeslutterIgjen).contains("\"status\":\"TIL_BESLUTNING\"").contains("\"tilbakesending\":null")
            .contains("\"kanVurdere\":false")
        assertThat(client.beslutt(sakMedTilgang, "Z222222", "GODKJENT").status).isEqualTo(HttpStatusCode.OK)
    }

    @Test
    fun `handlinger viser hva innlogget bruker kan gjøre i saken`() = testApp { client, _ ->
        client.opprett(sakMedTilgang)
        assertThat(client.hentSak(sakMedTilgang, "Z111111").bodyAsText())
            .contains("\"kanVurdere\":true").contains("\"kanBeslutte\":false")
        // Uten veilederrollen er saken read-only også når den er hos veileder
        assertThat(client.hentSak(sakMedTilgang, "Z333333").bodyAsText()).contains("\"kanVurdere\":false")

        client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null)
        // Veileder ser saken read-only hos beslutter, og kan ikke beslutte egen vurdering
        assertThat(client.hentSak(sakMedTilgang, "Z111111").bodyAsText())
            .contains("\"kanVurdere\":false").contains("\"kanBeslutte\":false")
        assertThat(client.hentSak(sakMedTilgang, "Z222222").bodyAsText())
            .contains("\"kanVurdere\":false").contains("\"kanBeslutte\":true")
        assertThat(client.hentSak(sakMedTilgang, "Z333333").bodyAsText()).contains("\"kanBeslutte\":false")
    }

    @Test
    fun `gir 403 når aap-tilgang avviser og 404 når saken ikke er opprettet`() = testApp { client, _ ->
        client.opprett(sakUtenTilgang)
        val utenTilgang = client.get("/api/11-12/$sakUtenTilgang/relevans") { bearerAuth(saksbehandlerToken()) }
        assertThat(utenTilgang.status).isEqualTo(HttpStatusCode.Forbidden)

        val ikkeOpprettet = client.get("/api/11-12/2024-555/relevans") { bearerAuth(saksbehandlerToken()) }
        assertThat(ikkeOpprettet.status).isEqualTo(HttpStatusCode.NotFound)
    }

    @Test
    fun `alle svar fra api-et er JSON, også feil`() = testApp { client, _ ->
        val svar = listOf(
            client.opprett(sakMedTilgang),
            client.lagreRelevans(sakMedTilgang, "Z111111"),
            client.lagreRelevans(sakMedTilgang, "Z222222"),
            client.lagreVilkår(sakMedTilgang, "Z111111", deltar = true, sluttdato = null),
            client.lagreVilkår(sakMedTilgang, "Z111111", deltar = false, sluttdato = null),
            client.lagreRelevans(sakMedTilgang, "Z111111"),
            client.beslutt(sakMedTilgang, "Z222222", "GODKJENT"),
            client.get("/api/11-12/2024-555") { bearerAuth(saksbehandlerToken()) },
            client.get("/api/11-12/$sakMedTilgang"),
            client.get("/api/finnes-ikke") { bearerAuth(saksbehandlerToken()) },
        )

        assertThat(svar.map { it.status.value }).containsExactly(201, 201, 403, 400, 201, 409, 200, 404, 401, 404)
        svar.forEach { respons ->
            assertThat(respons.contentType()?.withoutParameters())
                .describedAs("${respons.call.request.url} ${respons.status}")
                .isEqualTo(ContentType.Application.Json)
        }
    }

    @Test
    fun `gir 401 uten token`() = testApp { client, _ ->
        assertThat(client.get("/api/11-12/$sakMedTilgang").status).isEqualTo(HttpStatusCode.Unauthorized)
    }

    private suspend fun HttpClient.hentSak(saksnummer: String, navIdent: String = "Z999999") =
        get("/api/11-12/$saksnummer") { bearerAuth(saksbehandlerToken(navIdent)) }

    private suspend fun HttpClient.beslutt(saksnummer: String, navIdent: String, utfall: String, kommentar: String? = null) =
        post("/api/11-12/$saksnummer/beslutt") {
            bearerAuth(saksbehandlerToken(navIdent))
            contentType(ContentType.Application.Json)
            setBody(mapOf("utfall" to utfall, "kommentar" to kommentar))
        }

    private suspend fun HttpClient.lagreRelevans(saksnummer: String, navIdent: String) =
        post("/api/11-12/$saksnummer/relevans") {
            bearerAuth(saksbehandlerToken(navIdent))
            contentType(ContentType.Application.Json)
            setBody(mapOf("relevans" to "JA", "begrunnelse" to null))
        }

    private fun vilkårBody(erIArbeid: Boolean, økeArbeidsevne: Boolean?, kommeIArbeid: Boolean?) = mapOf(
        "vilkårsvurdering" to "Begrunnelse",
        "erIArbeid" to erIArbeid,
        "erNærVedÅØkeArbeidsevnen" to økeArbeidsevne,
        "erNærVedÅKommeIArbeid" to kommeIArbeid,
        "deltarPåOpplæringstiltak" to false,
        "opplæringstiltakSluttdato" to null,
        "begrunnelseTilBrev" to "ER_I_ARBEID_OG_SKAL_ØKE",
        "brevtekst" to "Brevtekst",
    )

    private suspend fun HttpClient.opprett(saksnummer: String) =
        post("/api/11-12/$saksnummer/opprett") { bearerAuth(m2mToken(trigger)) }

    private suspend fun HttpClient.lagreVilkår(saksnummer: String, navIdent: String, deltar: Boolean, sluttdato: String?) =
        post("/api/11-12/$saksnummer/vilkar") {
            bearerAuth(saksbehandlerToken(navIdent))
            contentType(ContentType.Application.Json)
            setBody(
                mapOf(
                    "vilkårsvurdering" to "Begrunnelse",
                    "erIArbeid" to false,
                    "erNærVedÅØkeArbeidsevnen" to null,
                    "erNærVedÅKommeIArbeid" to true,
                    "deltarPåOpplæringstiltak" to deltar,
                    "opplæringstiltakSluttdato" to sluttdato,
                    "begrunnelseTilBrev" to "ER_I_ARBEID_OG_SKAL_ØKE",
                    "brevtekst" to "Brevtekst",
                )
            )
        }

    private fun DataSource.tell(sql: String): Int = connection.use { con ->
        con.createStatement().use { stmt -> stmt.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }
    }

    private fun saksbehandlerToken(navIdent: String = "Z999999") = token(
        JWTClaimsSet.Builder().subject("saksbehandler").claim("oid", "en-annen-oid").claim("NAVident", navIdent)
    )

    // M2M-token: sub og oid er like, og idtyp er "app"
    private fun m2mToken(azpName: String) = token(
        JWTClaimsSet.Builder().subject("app-oid").claim("oid", "app-oid").claim("idtyp", "app").claim("azp_name", azpName)
    )

    private fun token(claims: JWTClaimsSet.Builder): String =
        SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims.expirationTime(Date(System.currentTimeMillis() + 60_000)).build())
            .apply { sign(MACSigner(ByteArray(32))) }
            .serialize()
}
