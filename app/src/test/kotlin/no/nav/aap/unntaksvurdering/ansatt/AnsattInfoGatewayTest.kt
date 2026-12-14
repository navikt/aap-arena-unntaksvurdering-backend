package no.nav.aap.unntaksvurdering.ansatt

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import org.assertj.core.api.Assertions.assertThat
import java.time.LocalDate
import java.util.Date
import kotlin.test.BeforeTest
import kotlin.test.Test

class AnsattInfoGatewayTest {
    private val tokenProvider = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = OidcToken(
            SignedJWT(JWSHeader(JWSAlgorithm.HS256), JWTClaimsSet.Builder()
                .expirationTime(Date(System.currentTimeMillis() + 60_000)).build())
                .apply { sign(MACSigner(ByteArray(32))) }.serialize()
        )
    }

    private val json = headersOf("Content-Type", "application/json")

    @BeforeTest
    fun setup() {
        System.setProperty("INTEGRASJON_NOM_URL", "http://nom/graphql")
        System.setProperty("INTEGRASJON_NOM_SCOPE", "api://nom/.default")
        System.setProperty("INTEGRASJON_NORG_URL", "http://norg2")
    }

    // Cachen er felles for alle instanser, så hver test bruker sin egen ident
    @Test
    fun `henter navn fra NOM og navnet på enheten med daglig oppfølging fra Norg2`() = runBlocking<Unit> {
        val iGår = LocalDate.now().minusDays(1)
        val gateway = AnsattInfoGatewayImpl(
            HttpKlient.lag(MockEngine { request ->
                when (request.url.toString()) {
                    "http://nom/graphql" -> {
                        assertThat(String(request.body.toByteArray())).contains("\"navIdent\":\"Z100001\"")
                        respond(
                            """{"data":{"ressurs":{"visningsnavn":"Vera Veileder","orgTilknytning":[
                              {"orgEnhet":{"remedyEnhetId":"0999"},"erDagligOppfolging":true,"gyldigFom":"2020-01-01","gyldigTom":"$iGår"},
                              {"orgEnhet":{"remedyEnhetId":"0315"},"erDagligOppfolging":true,"gyldigFom":"2020-01-01","gyldigTom":null},
                              {"orgEnhet":{"remedyEnhetId":"4491"},"erDagligOppfolging":false,"gyldigFom":"2020-01-01","gyldigTom":null}
                            ]}}}""",
                            HttpStatusCode.OK, json,
                        )
                    }
                    "http://norg2/norg2/api/v1/enhet/0315" ->
                        respond("""{"enhetNr":"0315","navn":"Nav Grünerløkka","type":"LOKAL"}""", HttpStatusCode.OK, json)
                    else -> error("Uventet kall: ${request.url}")
                }
            }),
            tokenProvider,
        )

        assertThat(gateway.hentNavnOgEnhet("Z100001")).isEqualTo(AnsattNavnOgEnhet("Vera Veileder", "Nav Grünerløkka", "0315"))
    }

    @Test
    fun `gir null i stedet for feil når oppslaget feiler`() = runBlocking<Unit> {
        val gateway = AnsattInfoGatewayImpl(
            HttpKlient.lag(MockEngine { respondError(HttpStatusCode.InternalServerError) }),
            tokenProvider,
        )

        assertThat(gateway.hentNavnOgEnhet("Z100002")).isNull()
    }
}
