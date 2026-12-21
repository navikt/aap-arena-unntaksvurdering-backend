package no.nav.aap.unntaksvurdering.jobb

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import no.nav.aap.unntaksvurdering.HttpKlient
import org.assertj.core.api.Assertions.assertThat
import kotlin.test.BeforeTest
import kotlin.test.Test

class NaisLederGatewayTest {
    private val elector = HttpKlient.lag(MockEngine { request ->
        assertThat(request.url.toString()).isEqualTo("http://localhost:4040/")
        respond(
            """{"name":"unntaksvurdering-abc","last_update":"2026-12-21T03:00:00Z"}""",
            HttpStatusCode.OK,
            headersOf("Content-Type", "application/json"),
        )
    })

    @BeforeTest
    fun setup() {
        System.setProperty("ELECTOR_GET_URL", "http://localhost:4040/")
    }

    @Test
    fun `poden er leder bare når elector svarer med podens hostname`() = runBlocking {
        assertThat(NaisLederGateway(elector, hostname = "unntaksvurdering-abc").erLeder()).isTrue()
        assertThat(NaisLederGateway(elector, hostname = "unntaksvurdering-xyz").erLeder()).isFalse()
    }
}
