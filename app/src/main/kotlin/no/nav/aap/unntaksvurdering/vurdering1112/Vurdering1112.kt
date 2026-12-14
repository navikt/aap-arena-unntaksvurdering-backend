package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.unntaksvurdering.Personident
import java.time.LocalDateTime
import java.util.UUID

/**
 * Arenasaksnummer på formatet `år-løpenummer`, f.eks. `2024-123`.
 */
@JvmInline
value class Arenasaksnummer private constructor(val verdi: String) {
    override fun toString() = verdi

    companion object {
        private val format = Regex("""^\d{4}-\d{1,9}$""")

        fun fraString(verdi: String?): Arenasaksnummer? =
            verdi?.takeIf { format.matches(it) }?.let(::Arenasaksnummer)
    }
}

/**
 * Tilstanden til en 11-12-vurdering.
 *
 * ```
 * ÅPEN ──(vilkår lagret)──> TIL_BESLUTNING ──(godkjent)──> BESLUTTET
 *                              │      ▲
 *                 (sendt tilbake)     (nytt vilkår lagret)
 *                              ▼      │
 *                            SENDT_TILBAKE
 * ```
 *
 * Relevans NEI fra ÅPEN eller SENDT_TILBAKE går rett til AVSLUTTET, uten beslutter.
 */
enum class Vurdering1112Status {
    /** Hos veileder. Vurderingene kan endres. */
    ÅPEN,

    /** Hos beslutter. Vurderingene er låst. */
    TIL_BESLUTNING,

    /** Beslutter har sendt tilbake med kommentar. Veileder må lagre ny vilkårsvurdering. */
    SENDT_TILBAKE,

    /** Godkjent av beslutter. Vurderingene er låst. */
    BESLUTTET,

    /** Relevans NEI: vilkårene vurderes ikke, og behandlingen går ikke til beslutter. Vurderingene er låst. */
    AVSLUTTET;

    val kanVurderes: Boolean get() = this == ÅPEN || this == SENDT_TILBAKE
    val kanBesluttes: Boolean get() = this == TIL_BESLUTNING
    val erAvsluttet: Boolean get() = this == BESLUTTET || this == AVSLUTTET
}

/**
 * Én behandling av 11-12 på en arenasak. Tilsvarer en behandling i behandlingsflyt: grunnlagene henger på denne.
 * En arenasak kan ha flere, men bare én som ikke er avsluttet ([Vurdering1112Status.erAvsluttet]).
 *
 * [id] er intern nøkkel for fremmednøkler. [behandlingId] er det eneste som eksponeres utad.
 */
data class Vurdering1112(
    val id: Long,
    val behandlingId: UUID,
    val arenasaksnummer: Arenasaksnummer,
    val personident: Personident,
    /** Arenas interne sakId. `null` for behandlinger opprettet før den ble lagret. */
    val arenaSakId: String?,
    val status: Vurdering1112Status,
    val opprettetTid: LocalDateTime,
)

/**
 * Hvem som har gjort en vurdering. Automatiske vurderinger lagres med [KELVIN].
 */
object VurdertAv {
    const val KELVIN = "Kelvin"
}

/**
 * Felles for alle vurderinger: hvem som vurderte, når, og om den er besluttet.
 */
data class Sporing(
    val vurdertAv: String,
    val opprettetTid: LocalDateTime,
    val besluttetAv: String? = null,
    val besluttetTid: LocalDateTime? = null,
)
