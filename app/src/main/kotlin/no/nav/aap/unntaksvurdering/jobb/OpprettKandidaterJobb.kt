package no.nav.aap.unntaksvurdering.jobb

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import kotlinx.coroutines.delay
import no.nav.aap.unntaksvurdering.Metrics
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.arenaoppslag.Unntaksvurderingskandidat
import no.nav.aap.unntaksvurdering.vurdering1112.OpprettResultat
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112Service
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.toKotlinDuration

private val OSLO = ZoneId.of("Europe/Oslo")
private val KJØRETIDSPUNKT = LocalTime.of(3, 0)
private const val MAKS_NYE_FORSØK = 3
private val TID_MELLOM_FORSØK = 1.hours

/** Feiler en kandidat med så få dager igjen til fristen, logges det som feil, fordi den snart faller ut av lista. */
private const val DAGER_FØR_FRIST_VARSEL = 3L

sealed interface Kjøring {
    /** En annen pod er leder og kjører jobben. */
    data object IkkeLeder : Kjøring

    /** Fikk ikke spurt elector eller hentet kandidater. Ingenting er forsøkt opprettet. */
    data object Avbrutt : Kjøring

    data class Ferdig(val opprettet: Int, val hoppetOver: Int, val feilet: List<Unntaksvurderingskandidat>) : Kjøring

    val skalPrøvesIgjen: Boolean
        get() = this == Avbrutt || (this is Ferdig && feilet.isNotEmpty())
}

/**
 * Oppretter behandlinger for kandidatene fra arenaoppslag hver natt kl. 03:00 norsk tid. Bare lederen blant podene
 * kjører den.
 *
 * Mislykkes kjøringen, prøver jobben igjen hver time opptil [MAKS_NYE_FORSØK] ganger, og ellers neste natt. Det er
 * trygt å kjøre flere ganger: saken får bare én behandling per vedtak i Arena. arenaoppslag regner ut kandidatene
 * på nytt ved hvert kall, så en kandidat som ikke ble opprettet, kommer med igjen så lenge fristen ikke er passert.
 */
class OpprettKandidaterJobb(
    private val vurdering1112Service: Vurdering1112Service,
    private val arenaoppslagGateway: ArenaoppslagGateway,
    private val lederGateway: LederGateway,
    private val clock: Clock = Clock.systemUTC(),
    private val vent: suspend (Duration) -> Unit = { delay(it) },
) {
    init {
        // Registrerer metrikkene med en gang, så de finnes i Prometheus før første kjøring
        JobbMetrikker.sisteVellykkedeKjøring
    }

    suspend fun kjørHverNatt(): Nothing {
        var neste = nesteNattligeKjøring(clock.instant())
        while (true) {
            logger.info("Neste kjøring er {}", neste.atZone(OSLO))
            vent(java.time.Duration.between(clock.instant(), neste).toKotlinDuration().coerceAtLeast(Duration.ZERO))
            kjørMedNyeForsøk()
            // Regnes fra den planlagte kjøringen også, så jobben ikke kjører to ganger samme natt om den våkner litt tidlig
            neste = nesteNattligeKjøring(maxOf(clock.instant(), neste))
        }
    }

    internal suspend fun kjørMedNyeForsøk(): Kjøring {
        var kjøring = kjørÉnGang()
        var nyeForsøk = 0
        while (kjøring.skalPrøvesIgjen && nyeForsøk < MAKS_NYE_FORSØK) {
            nyeForsøk++
            logger.info("Prøver igjen om {} (forsøk {} av {})", TID_MELLOM_FORSØK, nyeForsøk + 1, MAKS_NYE_FORSØK + 1)
            vent(TID_MELLOM_FORSØK)
            kjøring = kjørÉnGang()
        }
        if (kjøring.skalPrøvesIgjen) loggAtJobbenGirOpp(kjøring)
        return kjøring
    }

    /** [sjekkLeder] er `false` ved manuell kjøring, som skal virke uansett hvilken pod kallet treffer. */
    internal suspend fun kjørÉnGang(sjekkLeder: Boolean = true): Kjøring {
        if (sjekkLeder) {
            val erLeder = prøv("Kunne ikke spørre elector om hvem som er leder") { lederGateway.erLeder() }
                ?: return Kjøring.Avbrutt
            if (!erLeder) {
                logger.info("Poden er ikke leder, så en annen pod oppretter kandidatene")
                return Kjøring.IkkeLeder
            }
        }
        val kandidater = prøv("Kunne ikke hente kandidater fra arenaoppslag") {
            arenaoppslagGateway.hentUnntaksvurderingskandidater()
        } ?: return Kjøring.Avbrutt
        logger.info("Hentet {} kandidater for vurdering av unntak etter § 11-12", kandidater.size)

        val idag = LocalDate.now(clock.withZone(OSLO))
        var opprettet = 0
        var hoppetOver = 0
        val feilet = mutableListOf<Unntaksvurderingskandidat>()
        for (kandidat in kandidater) {
            when (opprett(kandidat, idag)) {
                Utfall.OPPRETTET -> opprettet++
                Utfall.HOPPET_OVER -> hoppetOver++
                Utfall.FEILET -> feilet += kandidat
            }
        }

        logger.info("Kjøringen er ferdig. Opprettet={}, hoppet over={}, feilet={}", opprettet, hoppetOver, feilet.size)
        if (feilet.isEmpty()) JobbMetrikker.sisteVellykkedeKjøring.set(clock.instant().epochSecond)
        return Kjøring.Ferdig(opprettet, hoppetOver, feilet)
    }

    private suspend fun opprett(kandidat: Unntaksvurderingskandidat, idag: LocalDate): Utfall {
        val utfall = try {
            when (vurdering1112Service.opprett(kandidat.arenasaksnummer, kandidat.arenaVedtakId)) {
                is OpprettResultat.Opprettet -> Utfall.OPPRETTET
                is OpprettResultat.ÅpenBehandlingFinnes, is OpprettResultat.VedtaketErBehandlet -> Utfall.HOPPET_OVER
                OpprettResultat.SakFinnesIkkeIArena -> {
                    loggFeiletKandidat(kandidat, idag, "arenaoppslag fant ikke saken", null)
                    Utfall.FEILET
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loggFeiletKandidat(kandidat, idag, "kallet feilet", e)
            Utfall.FEILET
        }
        JobbMetrikker.kandidat(utfall).increment()
        return utfall
    }

    private fun loggFeiletKandidat(kandidat: Unntaksvurderingskandidat, idag: LocalDate, årsak: String, feil: Exception?) {
        val dagerTilFrist = ChronoUnit.DAYS.between(idag, kandidat.frist)
        val melding = "Kunne ikke opprette behandling for kandidat ({}). Saksnummer={}, vedtakId={}, frist={}, dager til frist={}"
        val argumenter = arrayOf(årsak, kandidat.arenasaksnummer, kandidat.arenaVedtakId, kandidat.frist, dagerTilFrist, feil)
        if (dagerTilFrist <= DAGER_FØR_FRIST_VARSEL) {
            logger.error(melding, *argumenter)
        } else {
            logger.warn(melding, *argumenter)
        }
    }

    private fun loggAtJobbenGirOpp(kjøring: Kjøring) {
        val forsøk = MAKS_NYE_FORSØK + 1
        if (kjøring !is Kjøring.Ferdig) {
            logger.error("Jobben feilet i alle {} forsøk. Prøver igjen neste natt kl. {}.", forsøk, KJØRETIDSPUNKT)
            return
        }
        val idag = LocalDate.now(clock.withZone(OSLO))
        val fristNær = kjøring.feilet.filter { ChronoUnit.DAYS.between(idag, it.frist) <= DAGER_FØR_FRIST_VARSEL }
        // Telles først her, så en feil som går over ved neste forsøk ikke gir varsel
        JobbMetrikker.fristNærFeilet.increment(fristNær.size.toDouble())
        logger.error(
            "{} kandidater er ikke opprettet etter {} forsøk, og {} av dem har frist innen {} dager: {}. " +
                "Prøver igjen neste natt kl. {}.",
            kjøring.feilet.size, forsøk, fristNær.size, DAGER_FØR_FRIST_VARSEL,
            fristNær.map { it.arenasaksnummer.verdi }, KJØRETIDSPUNKT,
        )
    }

    private suspend fun <T> prøv(feilmelding: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.error(feilmelding, e)
        null
    }

    private enum class Utfall { OPPRETTET, HOPPET_OVER, FEILET }

    private companion object {
        val logger = LoggerFactory.getLogger(OpprettKandidaterJobb::class.java)
    }

    private object JobbMetrikker {
        val sisteVellykkedeKjøring = AtomicLong(0)

        init {
            Gauge.builder("unntaksvurdering.jobb.siste.vellykkede.kjoring", sisteVellykkedeKjøring) { it.get().toDouble() }
                .description("Tidspunkt for siste kjøring der alle kandidater ble behandlet, i sekunder siden epoch")
                .baseUnit("seconds")
                .register(Metrics.prometheus)
        }

        val fristNærFeilet: Counter = Counter.builder("unntaksvurdering.kandidat.frist.naer.feilet")
            .description(
                "Kandidater med frist innen $DAGER_FØR_FRIST_VARSEL dager som ikke ble opprettet etter siste forsøk"
            )
            .register(Metrics.prometheus)

        fun kandidat(utfall: Utfall): Counter = Counter.builder("unntaksvurdering.kandidat")
            .description("Forsøk på å opprette behandling for en kandidat, per utfall")
            .tag("utfall", utfall.name.lowercase())
            .register(Metrics.prometheus)
    }
}

/** Første kl. 03:00 norsk tid etter [etter]. Følger sommertid og vintertid. */
internal fun nesteNattligeKjøring(etter: Instant): Instant {
    val iDag = etter.atZone(OSLO).toLocalDate().atTime(KJØRETIDSPUNKT).atZone(OSLO).toInstant()
    return if (iDag.isAfter(etter)) iDag
    else etter.atZone(OSLO).toLocalDate().plusDays(1).atTime(KJØRETIDSPUNKT).atZone(OSLO).toInstant()
}
