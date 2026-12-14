package no.nav.aap.unntaksvurdering.arkivering

import no.nav.aap.unntaksvurdering.ansatt.AnsattNavnOgEnhet
import no.nav.aap.unntaksvurdering.relevans.Relevans1112
import no.nav.aap.unntaksvurdering.relevans.RelevansVurdering
import no.nav.aap.unntaksvurdering.vilkar.BegrunnelseTilBrev
import no.nav.aap.unntaksvurdering.vilkar.VilkarVurdering
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112
import no.nav.aap.unntaksvurdering.vurdering1112.VurdertAv
import java.time.LocalDateTime
import java.util.UUID

/**
 * Komplett dokumentasjon av en besluttet 11-12-vurdering, arkivert i Joark som JSON (maskinlesbar) og PDF/A.
 * Databasen vår slettes etter ett år, så dette er det som består. Navn og enhet er frosset slik de var da
 * behandlingen ble besluttet. Endringer i feltene må gjøres ved å øke [versjon].
 */
data class Arkivdokument1112(
    val versjon: Int = VERSJON,
    val dokumenttype: String = DOKUMENTTYPE,
    val lovhjemmel: String = LOVHJEMMEL,
    val opprettet: LocalDateTime,
    val behandlingId: UUID,
    val sak: ArkivSak,
    val bruker: ArkivBruker,
    val relevans: ArkivRelevans,
    val vilkår: ArkivVilkår,
    val beslutning: ArkivBeslutning,
) {
    companion object {
        const val VERSJON = 1
        const val DOKUMENTTYPE = "UNNTAKSVURDERING_11_12"
        const val LOVHJEMMEL = "Folketrygdloven § 11-12"
    }
}

data class ArkivSak(val arenasaksnummer: String, val arenaSakId: String)

/** `navn` er `null` når PDL ikke kjenner personen. */
data class ArkivBruker(val fødselsnummer: String, val navn: String?)

/** Navn og enhet er `null` for automatiske vurderinger fra Kelvin. */
data class ArkivAnsatt(val ident: String, val navn: String?, val enhetsnummer: String?, val enhetsnavn: String?)

data class ArkivHandling(val av: ArkivAnsatt, val tidspunkt: LocalDateTime)

data class ArkivRelevans(val relevans: Relevans1112, val begrunnelse: String?, val vurdert: ArkivHandling)

data class ArkivVilkår(
    val vilkårsvurdering: String,
    val erIArbeid: Boolean,
    val erNærVedÅØkeArbeidsevnen: Boolean?,
    val erNærVedÅKommeIArbeid: Boolean?,
    val deltarPåOpplæringstiltak: Boolean,
    val opplæringstiltakSluttdato: java.time.LocalDate?,
    val begrunnelseTilBrev: BegrunnelseTilBrev,
    val brevtekst: String,
    val vurdert: ArkivHandling,
)

data class ArkivBeslutning(val utfall: String, val besluttet: ArkivHandling)

/**
 * Bygger dokumentet fra de aktive vurderingene. Gir `null` når navn mangler for en ansatt, så vi aldri arkiverer et
 * dokument som ikke viser hvem som gjorde hva. Kelvin er ikke en ansatt og trenger ikke navn.
 */
fun lagArkivdokument(
    vurdering1112: Vurdering1112,
    arenaSakId: String,
    brukerNavn: String?,
    relevans: RelevansVurdering,
    vilkår: VilkarVurdering,
    beslutter: String,
    tidspunkt: LocalDateTime,
    ansatte: Map<String, AnsattNavnOgEnhet>,
): Arkivdokument1112? {
    fun ansatt(ident: String): ArkivAnsatt? =
        if (ident == VurdertAv.KELVIN) ArkivAnsatt(ident, null, null, null)
        else ansatte[ident]?.let { ArkivAnsatt(ident, it.navn, it.enhetsnummer, it.enhetsnavn) }

    val relevansVurdertAv = ansatt(relevans.sporing.vurdertAv) ?: return null
    val vilkårVurdertAv = ansatt(vilkår.sporing.vurdertAv) ?: return null
    val besluttetAv = ansatt(beslutter) ?: return null

    return Arkivdokument1112(
        opprettet = tidspunkt,
        behandlingId = vurdering1112.behandlingId,
        sak = ArkivSak(vurdering1112.arenasaksnummer.verdi, arenaSakId),
        bruker = ArkivBruker(vurdering1112.personident.verdi, brukerNavn),
        relevans = ArkivRelevans(
            relevans.relevans, relevans.begrunnelse, ArkivHandling(relevansVurdertAv, relevans.sporing.opprettetTid),
        ),
        vilkår = ArkivVilkår(
            vilkår.vilkårsvurdering, vilkår.erIArbeid, vilkår.erNærVedÅØkeArbeidsevnen,
            vilkår.erNærVedÅKommeIArbeid, vilkår.deltarPåOpplæringstiltak, vilkår.opplæringstiltakSluttdato,
            vilkår.begrunnelseTilBrev, vilkår.brevtekst, ArkivHandling(vilkårVurdertAv, vilkår.sporing.opprettetTid),
        ),
        beslutning = ArkivBeslutning("GODKJENT", ArkivHandling(besluttetAv, tidspunkt)),
    )
}
