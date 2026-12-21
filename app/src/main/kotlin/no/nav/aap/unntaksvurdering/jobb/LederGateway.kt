package no.nav.aap.unntaksvurdering.jobb

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import no.nav.aap.komponenter.config.configForKey
import no.nav.aap.unntaksvurdering.HttpKlient
import org.slf4j.LoggerFactory
import java.net.InetAddress

/**
 * Avgjør om denne poden skal kjøre jobber som bare én pod kan kjøre.
 */
interface LederGateway : AutoCloseable {
    suspend fun erLeder(): Boolean
}

/**
 * Spør elector-sidecaren Nais legger til med `leaderElection: true`. Lederen kan bytte når en pod blir slettet,
 * så spør rett før jobben kjører, ikke bare ved oppstart.
 *
 * Uten `ELECTOR_GET_URL` (leaderElection er ikke slått på) er ingen pod leder, så jobben aldri kjører på flere
 * pods samtidig.
 */
class NaisLederGateway(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val hostname: String = System.getenv("HOSTNAME") ?: InetAddress.getLocalHost().hostName,
) : LederGateway {
    private val electorUrl by lazy { configForKey("ELECTOR_GET_URL") }

    override suspend fun erLeder(): Boolean {
        val url = electorUrl ?: run {
            logger.warn("ELECTOR_GET_URL er ikke satt. Er leaderElection slått på i Nais-manifestet?")
            return false
        }
        val leder: LederSvar = httpClient.get(url).body()
        return leder.name == hostname
    }

    override fun close() = httpClient.close()

    private companion object {
        val logger = LoggerFactory.getLogger(NaisLederGateway::class.java)
    }
}

private data class LederSvar(val name: String)
