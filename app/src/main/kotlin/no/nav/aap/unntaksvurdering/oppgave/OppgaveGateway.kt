package no.nav.aap.unntaksvurdering.oppgave

import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import no.nav.aap.komponenter.config.requiredConfigForKey
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureM2MTokenProvider
import no.nav.aap.unntaksvurdering.HttpKlient
import no.nav.aap.unntaksvurdering.MdcKeys
import no.nav.aap.unntaksvurdering.vurdering1112.Behandling1112Status
import org.slf4j.MDC
import java.time.LocalDateTime
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Kopi av `Vurdering1112OppdatertHendelse` fra api-kontrakten til aap-oppgave. Byttes ut med kontrakten når den er
 * publisert.
 */
data class Vurdering1112OppdatertHendelse(
    val referanse: UUID,
    val arenasaksnummer: String,
    val personIdent: String,
    val opprettetTidspunkt: LocalDateTime,
    val status: Vurdering1112Oppgavestatus,
    val sendtTilBeslutningAv: String? = null,
    val sendtTilBeslutningTidspunkt: LocalDateTime? = null,
    val retur: Vurdering1112Retur? = null,
    val vurdertAv: List<String> = emptyList(),
)

/**
 * `Vurdering1112Status` i kontrakten til aap-oppgave. Holdes adskilt fra vår [Behandling1112Status], så en ny status
 * hos oss gir kompileringsfeil i [tilOppgavestatus] i stedet for et kall aap-oppgave avviser.
 */
enum class Vurdering1112Oppgavestatus {
    ÅPEN,
    TIL_BESLUTNING,
    SENDT_TILBAKE,
    BESLUTTET,
    AVSLUTTET,
}

fun Behandling1112Status.tilOppgavestatus(): Vurdering1112Oppgavestatus = when (this) {
    Behandling1112Status.ÅPEN -> Vurdering1112Oppgavestatus.ÅPEN
    Behandling1112Status.TIL_BESLUTNING -> Vurdering1112Oppgavestatus.TIL_BESLUTNING
    Behandling1112Status.SENDT_TILBAKE -> Vurdering1112Oppgavestatus.SENDT_TILBAKE
    Behandling1112Status.BESLUTTET -> Vurdering1112Oppgavestatus.BESLUTTET
    Behandling1112Status.AVSLUTTET -> Vurdering1112Oppgavestatus.AVSLUTTET
}

data class Vurdering1112Retur(
    val beslutter: String,
    val begrunnelse: String?,
    val tidspunkt: LocalDateTime,
)

interface OppgaveGateway : AutoCloseable {
    /**
     * @throws OppgaveIkkeOppdatertException når aap-oppgave ikke kan nås eller svarer med feil
     */
    suspend fun oppdater(hendelse: Vurdering1112OppdatertHendelse)
}

class OppgaveIkkeOppdatertException(melding: String, cause: Throwable? = null) : RuntimeException(melding, cause)

// aap-oppgave holdes inne i transaksjonen som lagrer, så tidsavbruddet holdes kort: ellers kan en treg aap-oppgave
// holde alle connections i poolen.
private val TIDSAVBRUDD = 3.seconds

// Endepunktet i aap-oppgave godtar bare app-token med rollen oppdater-arena-1112-oppgaver, så vi bruker M2M også
// når saksbehandler er kjent.
class OppgaveGatewayImpl(
    private val httpClient: HttpClient = HttpKlient.lag(),
    private val tokenProvider: TokenProvider = AzureM2MTokenProvider,
) : OppgaveGateway {
    private val baseUrl by lazy { requiredConfigForKey("INTEGRASJON_OPPGAVE_URL").trimEnd('/') }
    private val scope by lazy { requiredConfigForKey("INTEGRASJON_OPPGAVE_SCOPE") }

    override suspend fun oppdater(hendelse: Vurdering1112OppdatertHendelse) {
        try {
            val m2mToken = runInterruptible(Dispatchers.IO) {
                requireNotNull(tokenProvider.getToken(scope, null)) { "Mottok ikke M2M-token for aap-oppgave" }
            }
            httpClient.post("$baseUrl/oppdater-arena-1112-oppgaver") {
                timeout { requestTimeoutMillis = TIDSAVBRUDD.inWholeMilliseconds }
                bearerAuth(m2mToken.token())
                header("Nav-CallId", MDC.get(MdcKeys.CallId) ?: UUID.randomUUID().toString())
                contentType(ContentType.Application.Json)
                setBody(hendelse)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResponseException) {
            // Uten cause: meldingen til Ktor har svarteksten fra aap-oppgave, som kan gjengi deler av hendelsen
            throw OppgaveIkkeOppdatertException("aap-oppgave svarte ${e.response.status.value}")
        } catch (e: Exception) {
            throw OppgaveIkkeOppdatertException("Kunne ikke kalle aap-oppgave", e)
        }
    }

    override fun close() = httpClient.close()
}
