package no.nav.aap.unntaksvurdering.jobb

import kotlinx.coroutines.runBlocking
import no.nav.aap.arenaoppslag.kontrakt.apiv1.HarHistorikkResponse
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.unntaksvurdering.Metrics
import no.nav.aap.unntaksvurdering.Personident
import no.nav.aap.unntaksvurdering.TestDatabase
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.arenaoppslag.Unntaksvurderingskandidat
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGateway
import no.nav.aap.unntaksvurdering.oppgave.OppgaveIkkeOppdatertException
import no.nav.aap.unntaksvurdering.oppgave.Vurdering1112OppdatertHendelse
import no.nav.aap.unntaksvurdering.relevans.Relevans1112
import no.nav.aap.unntaksvurdering.relevans.RelevansVurdering
import no.nav.aap.unntaksvurdering.tell
import no.nav.aap.unntaksvurdering.vurdering1112.Arenasaksnummer
import no.nav.aap.unntaksvurdering.vurdering1112.Sporing
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112Service
import org.assertj.core.api.Assertions.assertThat
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class OpprettKandidaterJobbTest {
    private val oslo = ZoneId.of("Europe/Oslo")
    private val idag = LocalDate.now(oslo)

    private var kandidater: () -> List<Unntaksvurderingskandidat> = { emptyList() }
    private var kandidatoppslag = 0

    /** Saker der oppgave feiler så mange ganger som verdien sier, før den svarer. */
    private val oppgaveFeilerFor = mutableMapOf<String, Int>()

    private var erLeder = true

    private val arenaoppslagGateway = object : ArenaoppslagGateway {
        override suspend fun harHistorikk(personident: Personident, token: OidcToken) = HarHistorikkResponse.ja
        override suspend fun hentPersonidentForSak(arenasaksnummer: Arenasaksnummer) = Personident.fraString("12345678901")
        override suspend fun hentUnntaksvurderingskandidater(): List<Unntaksvurderingskandidat> {
            kandidatoppslag++
            return kandidater()
        }
        override fun close() {}
    }

    private val oppgaveGateway = object : OppgaveGateway {
        override suspend fun oppdater(hendelse: Vurdering1112OppdatertHendelse) {
            val gjenstående = oppgaveFeilerFor[hendelse.arenasaksnummer] ?: 0
            if (gjenstående > 0) {
                oppgaveFeilerFor[hendelse.arenasaksnummer] = gjenstående - 1
                throw OppgaveIkkeOppdatertException("aap-oppgave svarer ikke")
            }
        }
        override fun close() {}
    }

    private val lederGateway = object : LederGateway {
        override suspend fun erLeder() = erLeder
        override fun close() {}
    }

    private val ventetider = mutableListOf<Duration>()

    private fun testJobb(
        clock: Clock = Clock.systemUTC(),
        test: suspend (OpprettKandidaterJobb, Vurdering1112Service, DataSource) -> Unit,
    ) = runBlocking {
        val dataSource = TestDatabase.ny()
        Database.migrer(dataSource)
        val service = Vurdering1112Service(Database(dataSource), arenaoppslagGateway, oppgaveGateway)
        val jobb = OpprettKandidaterJobb(service, arenaoppslagGateway, lederGateway, clock) { ventetider += it }
        test(jobb, service, dataSource)
    }

    @Test
    fun `saken får bare én behandling per vedtak, også når behandlingen er avsluttet, men ny ved nytt vedtak`() =
        testJobb { jobb, service, dataSource ->
            kandidater = { listOf(kandidat("2024-1", vedtakId = 1)) }
            assertThat(jobb.kjørÉnGang()).isEqualTo(Kjøring.Ferdig(opprettet = 1, hoppetOver = 0, feilet = emptyList()))

            val behandling = service.hentAlle(sak("2024-1")).single()
            assertThat(behandling.arenaVedtakId).isEqualTo(1L)
            service.lagreRelevans(
                behandling,
                RelevansVurdering(Relevans1112.NEI_TILBAKE_I_ARBEID, "Er i jobb", Sporing("Z111111", LocalDateTime.now())),
            )

            assertThat(jobb.kjørÉnGang()).isEqualTo(Kjøring.Ferdig(opprettet = 0, hoppetOver = 1, feilet = emptyList()))

            kandidater = { listOf(kandidat("2024-1", vedtakId = 2)) }
            assertThat(jobb.kjørÉnGang()).isEqualTo(Kjøring.Ferdig(opprettet = 1, hoppetOver = 0, feilet = emptyList()))
            assertThat(dataSource.tell("SELECT COUNT(*) FROM behandling_11_12")).isEqualTo(2)
        }

    @Test
    fun `poden som ikke er leder, henter ikke kandidater og prøver ikke igjen`() = testJobb { jobb, _, _ ->
        erLeder = false
        kandidater = { listOf(kandidat("2024-1")) }

        assertThat(jobb.kjørMedNyeForsøk()).isEqualTo(Kjøring.IkkeLeder)
        assertThat(kandidatoppslag).isEqualTo(0)
        assertThat(ventetider).isEmpty()
    }

    @Test
    fun `feil på én kandidat stopper ikke resten, og nytt forsøk en time senere oppretter bare den som mangler`() =
        testJobb { jobb, _, dataSource ->
            kandidater = { listOf(kandidat("2024-1"), kandidat("2024-2"), kandidat("2024-3")) }
            oppgaveFeilerFor["2024-2"] = 1

            val kjøring = jobb.kjørMedNyeForsøk()

            assertThat(kjøring).isEqualTo(Kjøring.Ferdig(opprettet = 1, hoppetOver = 2, feilet = emptyList()))
            assertThat(ventetider).containsExactly(1.hours)
            assertThat(dataSource.tell("SELECT COUNT(*) FROM behandling_11_12")).isEqualTo(3)
        }

    @Test
    fun `gir opp etter tre nye forsøk med en time mellom`() = testJobb { jobb, _, _ ->
        kandidater = { error("arenaoppslag svarer ikke") }

        assertThat(jobb.kjørMedNyeForsøk()).isEqualTo(Kjøring.Avbrutt)
        assertThat(kandidatoppslag).isEqualTo(4)
        assertThat(ventetider).containsExactly(1.hours, 1.hours, 1.hours)
    }

    @Test
    fun `frist nær telles når jobben gir opp, bare for kandidater med frist innen tre dager som fortsatt feiler`() =
        testJobb { jobb, _, _ ->
            kandidater = {
                listOf(
                    kandidat("2024-1", frist = idag.plusDays(3)),
                    kandidat("2024-2", frist = idag.plusDays(4)),
                    kandidat("2024-3", frist = idag.plusDays(1)),
                )
            }
            oppgaveFeilerFor["2024-1"] = Int.MAX_VALUE
            oppgaveFeilerFor["2024-2"] = Int.MAX_VALUE
            // Går over ved neste forsøk, så den skal ikke gi varsel
            oppgaveFeilerFor["2024-3"] = 1
            val før = fristNærFeilet()

            jobb.kjørMedNyeForsøk()

            assertThat(fristNærFeilet() - før).isEqualTo(1.0)
        }

    @Test
    fun `siste vellykkede kjøring oppdateres bare når alle kandidater er behandlet`() {
        val delvis = Instant.parse("2026-01-01T02:00:00Z")
        testJobb(Clock.fixed(delvis, oslo)) { jobb, _, _ ->
            kandidater = { listOf(kandidat("2024-1")) }
            oppgaveFeilerFor["2024-1"] = 1
            jobb.kjørÉnGang()
            assertThat(sisteVellykkedeKjøring()).isNotEqualTo(delvis.epochSecond.toDouble())
        }

        val vellykket = Instant.parse("2026-01-02T02:00:00Z")
        testJobb(Clock.fixed(vellykket, oslo)) { jobb, _, _ ->
            kandidater = { listOf(kandidat("2024-1")) }
            jobb.kjørÉnGang()
            assertThat(sisteVellykkedeKjøring()).isEqualTo(vellykket.epochSecond.toDouble())
        }
    }

    @Test
    fun `neste kjøring er kl 03 norsk tid, samme natt før 03 og neste natt etter`() {
        assertThat(nesteNattligeKjøring(oslo("2026-01-10T02:59"))).isEqualTo(oslo("2026-01-10T03:00"))
        assertThat(nesteNattligeKjøring(oslo("2026-01-10T03:00"))).isEqualTo(oslo("2026-01-11T03:00"))
        assertThat(nesteNattligeKjøring(oslo("2026-01-10T23:30"))).isEqualTo(oslo("2026-01-11T03:00"))
    }

    @Test
    fun `neste kjøring følger sommertid og vintertid, så det ikke alltid er 24 timer mellom`() {
        // Klokka stilles fram natt til 29. mars og tilbake natt til 25. oktober 2026
        val vår = nesteNattligeKjøring(oslo("2026-03-28T03:00"))
        assertThat(vår).isEqualTo(oslo("2026-03-29T03:00"))
        assertThat(java.time.Duration.between(oslo("2026-03-28T03:00"), vår).toHours()).isEqualTo(23)

        val høst = nesteNattligeKjøring(oslo("2026-10-24T03:00"))
        assertThat(høst).isEqualTo(oslo("2026-10-25T03:00"))
        assertThat(java.time.Duration.between(oslo("2026-10-24T03:00"), høst).toHours()).isEqualTo(25)
    }

    private fun oslo(lokalTid: String): Instant = ZonedDateTime.of(LocalDateTime.parse(lokalTid), oslo).toInstant()

    private fun sak(saksnummer: String) = requireNotNull(Arenasaksnummer.fraString(saksnummer))

    private fun kandidat(saksnummer: String, vedtakId: Long = 1, frist: LocalDate = idag.plusWeeks(6)) =
        Unntaksvurderingskandidat(sak(saksnummer), vedtakId, frist)

    private fun fristNærFeilet() = Metrics.prometheus.get("unntaksvurdering.kandidat.frist.naer.feilet").counter().count()

    private fun sisteVellykkedeKjøring() =
        Metrics.prometheus.get("unntaksvurdering.jobb.siste.vellykkede.kjoring").gauge().value()
}
