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
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.jackson.jackson
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import no.nav.aap.arenaoppslag.kontrakt.apiv1.HarHistorikkResponse
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGatewayImpl
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.Date
import kotlin.time.Duration.Companion.hours

/**
 * Kjører appen lokalt med fakes for aap-tilgang, PDL og Texas. arenaoppslag er fake med mindre
 * INTEGRASJON_ARENAOPPSLAG_URL er satt.
 *
 * Database:
 * - DB_JDBC_URL satt: bruker den (f.eks. Postgres fra docker-compose.yml)
 * - ellers: starter Postgres med Testcontainers
 *
 * Kjør med run-konfigurasjonene i .run/.
 */
fun main() {
    val jdbcUrl = System.getenv("DB_JDBC_URL")?.takeIf { it.isNotBlank() } ?: startPostgresMedTestcontainers()
    println("----\nDATABASE: $jdbcUrl\n----")

    System.setProperty("nais.token.introspection.endpoint", "http://texas.local/introspect")

    println("----\nTOKEN (gyldig i 8 timer, NAVident=Z999999):\n${lagLokaltToken()}\n----")
    println("Fødselsnummer ${LokaleFakes.FNR_UTEN_TILGANG} gir 403. Fødselsnummer ${LokaleFakes.FNR_MED_TIDLIGERE_IDENT} har " +
        "tidligere ident ${LokaleFakes.TIDLIGERE_IDENT}.")

    embeddedServer(Netty, port = 8080) {
        server(
            dataSource = Database.opprettDataSource(DbConfig(jdbcUrl)),
            arenaoppslagGateway = arenaoppslagGateway(),
            tilgangGateway = LokaleFakes.tilgang,
            pdlGateway = LokaleFakes.pdl,
            texasHttpClient = LokaleFakes.texas,
        )
    }.start(wait = true)
}

/**
 * Fake som standard. Med INTEGRASJON_ARENAOPPSLAG_URL satt (f.eks. http://localhost:8087 for arenaoppslag sin
 * TestApp) kalles en lokalt kjørende arenaoppslag med den ekte gatewayen.
 */
private fun arenaoppslagGateway(): ArenaoppslagGateway {
    val url = System.getenv("INTEGRASJON_ARENAOPPSLAG_URL")?.takeIf { it.isNotBlank() }
    if (url == null) {
        println("ARENAOPPSLAG: fake")
        return LokaleFakes.arenaoppslag
    }
    println("ARENAOPPSLAG: $url")
    if (System.getenv("INTEGRASJON_ARENAOPPSLAG_SCOPE").isNullOrBlank()) {
        System.setProperty("INTEGRASJON_ARENAOPPSLAG_SCOPE", "api://local.aap.arenaoppslag/.default")
    }
    // Lokalt finnes ingen Texas å veksle token hos. arenaoppslag sin TestApp godtar alle token,
    // så vi sender saksbehandlers token videre uendret.
    val videresendToken = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = currentToken
    }
    return ArenaoppslagGatewayImpl(tokenProvider = videresendToken)
}

private fun startPostgresMedTestcontainers(): String {
    val postgres = PostgreSQLContainer("postgres:17").apply { start() }
    return "${postgres.jdbcUrl}&user=${postgres.username}&password=${postgres.password}"
}

private fun lagLokaltToken(): String {
    val claims = JWTClaimsSet.Builder()
        .subject("lokal-saksbehandler")
        .claim("oid", "lokal-oid")
        .claim("NAVident", "Z999999")
        .expirationTime(Date(System.currentTimeMillis() + 8.hours.inWholeMilliseconds))
        .build()
    return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
        .apply { sign(MACSigner(ByteArray(32))) }
        .serialize()
}

private object LokaleFakes {
    const val FNR_UTEN_TILGANG = "10987654321"
    const val FNR_MED_TIDLIGERE_IDENT = "12345678901"
    const val TIDLIGERE_IDENT = "11111111111"

    // Texas sier at alle token er gyldige; signaturen sjekkes ikke lokalt
    val texas = HttpClient(MockEngine {
        respond("""{"active":true}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    }) { install(ContentNegotiation) { jackson() } }

    val tilgang = object : TilgangGateway {
        override suspend fun harTilgangTilPerson(personident: Personident, token: OidcToken) =
            personident.verdi != FNR_UTEN_TILGANG

        override fun close() {}
    }

    val pdl = object : PdlGateway {
        override suspend fun hentAlleIdenter(personident: Personident) =
            if (personident.verdi == FNR_MED_TIDLIGERE_IDENT) {
                listOf(personident, Personident.fraString(TIDLIGERE_IDENT)!!)
            } else {
                listOf(personident)
            }

        override fun close() {}
    }

    val arenaoppslag = object : ArenaoppslagGateway {
        override suspend fun harHistorikk(personident: Personident, token: OidcToken) = HarHistorikkResponse.ja
        override fun close() {}
    }
}
