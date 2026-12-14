package no.nav.aap.unntaksvurdering.arkivering

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder
import com.openhtmltopdf.slf4j.Slf4jLogger
import com.openhtmltopdf.util.XRLog
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.FontStyle
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder.PdfAConformance
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.io.ByteArrayOutputStream
import java.time.format.DateTimeFormatter

private const val FONT = "Source Sans 3"
private val tidsformat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
private val datoformat = DateTimeFormatter.ofPattern("dd.MM.yyyy")

// openhtmltopdf logger til java.util.logging som standard, og går da utenom logback-oppsettet vårt
// Settes når filen lastes, altså før første PDF lages
private val loggerTilSlf4j = XRLog.setLoggerImpl(Slf4jLogger())

/**
 * Lager PDF/A-2u av [Arkivdokument1112]. PDF/A krever at alle fonter er bygget inn og at det finnes en fargeprofil,
 * så vi bruker Source Sans 3 (OFL) fra ressursene og sRGB-profilen som følger med JDK-en.
 */
fun lagPdfA(dokument: Arkivdokument1112): ByteArray {
    val ut = ByteArrayOutputStream()
    PdfRendererBuilder().apply {
        usePdfAConformance(PdfAConformance.PDFA_2_U)
        useColorProfile(ICC_Profile.getInstance(ColorSpace.CS_sRGB).data)
        useFont({ fontStrøm("SourceSans3-Regular.ttf") }, FONT, 400, FontStyle.NORMAL, true)
        useFont({ fontStrøm("SourceSans3-Bold.ttf") }, FONT, 700, FontStyle.NORMAL, true)
        withHtmlContent(lagHtml(dokument), null)
        toStream(ut)
    }.run()
    return ut.toByteArray()
}

private fun fontStrøm(navn: String) =
    requireNotNull(object {}.javaClass.getResourceAsStream("/fonts/$navn")) { "Fant ikke font $navn" }

internal fun lagHtml(d: Arkivdokument1112): String = """
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.0 Strict//EN" "http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd">
<html xmlns="http://www.w3.org/1999/xhtml" lang="nb">
<head>
<title>Vurdering av unntak etter folketrygdloven § 11-12</title>
<meta name="subject" content="Arenasak ${d.sak.arenasaksnummer}" />
<style>
  @page { size: A4; margin: 20mm; }
  body { font-family: '$FONT'; font-size: 11pt; color: #000; }
  h1 { font-size: 20pt; margin: 0 0 4pt 0; }
  h2 { font-size: 14pt; margin: 18pt 0 6pt 0; border-bottom: 1px solid #000; padding-bottom: 2pt; }
  table { width: 100%; border-collapse: collapse; }
  th { text-align: left; font-weight: bold; width: 38%; vertical-align: top; padding: 3pt 8pt 3pt 0; }
  td { vertical-align: top; padding: 3pt 0; }
  .tekst { white-space: pre-wrap; }
  .undertittel { margin: 0; }
</style>
</head>
<body>
<h1>Vurdering av unntak etter folketrygdloven § 11-12</h1>
<p class="undertittel">Arkivert dokumentasjon av en besluttet vurdering. Dokumentet er laget ${d.opprettet.format(tidsformat)}.</p>

<h2>Sak og bruker</h2>
<table>
${rad("Navn", d.bruker.navn ?: "Ikke tilgjengelig")}
${rad("Fødselsnummer", d.bruker.fødselsnummer)}
${rad("Arenasaksnummer", d.sak.arenasaksnummer)}
${rad("Arena sakId", d.sak.arenaSakId)}
${rad("Behandlings-ID", d.behandlingId.toString())}
</table>

<h2>Er det relevant å vurdere unntak etter § 11-12?</h2>
<table>
${rad("Svar", relevansTekst(d.relevans.relevans.name))}
${rad("Begrunnelse", d.relevans.begrunnelse ?: "Ingen begrunnelse", tekst = true)}
${handlingRader("Vurdert", d.relevans.vurdert)}
</table>

<h2>Vilkårsvurdering</h2>
<table>
${rad("Vilkårsvurdering", d.vilkår.vilkårsvurdering, tekst = true)}
${rad("Er brukeren i arbeid?", jaNei(d.vilkår.erIArbeid))}
${d.vilkår.erNærVedÅØkeArbeidsevnen?.let { rad("Er brukeren nær ved å øke arbeidsevnen?", jaNei(it)) }.orEmpty()}
${d.vilkår.erNærVedÅKommeIArbeid?.let { rad("Er brukeren nær ved å komme i arbeid?", jaNei(it)) }.orEmpty()}
${rad("Deltar på opplæringstiltak?", jaNei(d.vilkår.deltarPåOpplæringstiltak))}
${d.vilkår.opplæringstiltakSluttdato?.let { rad("Sluttdato for opplæringstiltak", it.format(datoformat)) }.orEmpty()}
${rad("Begrunnelse til brev", begrunnelseTekst(d.vilkår.begrunnelseTilBrev.name))}
${rad("Brevtekst", d.vilkår.brevtekst, tekst = true)}
${handlingRader("Vurdert", d.vilkår.vurdert)}
</table>

<h2>Beslutning</h2>
<table>
${rad("Utfall", "Godkjent")}
${handlingRader("Besluttet", d.beslutning.besluttet)}
</table>
</body>
</html>
""".trimIndent()

private fun rad(overskrift: String, verdi: String, tekst: Boolean = false) =
    "<tr><th>${esc(overskrift)}</th><td${if (tekst) " class=\"tekst\"" else ""}>${esc(verdi)}</td></tr>"

private fun handlingRader(verb: String, h: ArkivHandling): String {
    val a = h.av
    val hvem = if (a.navn == null) a.ident else "${a.navn} (${a.ident})"
    return rad("$verb av", hvem) +
        (a.enhetsnavn?.let { rad("Enhet", if (a.enhetsnummer != null) "$it (${a.enhetsnummer})" else it) } ?: "") +
        rad("$verb tidspunkt", h.tidspunkt.format(tidsformat))
}

private fun jaNei(verdi: Boolean) = if (verdi) "Ja" else "Nei"

private fun relevansTekst(navn: String) = when (navn) {
    "JA" -> "Ja"
    "NEI_TILBAKE_I_ARBEID" -> "Nei, brukeren er tilbake i arbeid og skal avslutte AAP før det er behov for unntak"
    "NEI_VURDERES_FOR_UFØRE" -> "Nei, brukeren vurderes for uføre og skal over på § 11-18"
    "NEI_AVKLART_TIL_ARBEID" -> "Nei, brukeren er avklart til arbeid og skal over på § 11-17"
    else -> navn
}

private fun begrunnelseTekst(navn: String) = when (navn) {
    "ER_I_ARBEID_OG_SKAL_ØKE" -> "Er i arbeid og skal øke"
    "NÆR_Å_SKAFFE_ARBEID" -> "Nær å skaffe arbeid"
    "OPPLÆRINGSTILTAK" -> "Opplæringstiltak"
    "ER_IKKE_NÆR_ARBEID" -> "Er ikke nær arbeid"
    "ANNET" -> "Annet"
    else -> navn
}

private fun esc(tekst: String): String = buildString(tekst.length) {
    for (c in tekst) when (c) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        // Kontrolltegn er ugyldige i XML og ville stoppet genereringen
        else -> if (c >= ' ' || c == '\n' || c == '\t') append(c)
    }
}
