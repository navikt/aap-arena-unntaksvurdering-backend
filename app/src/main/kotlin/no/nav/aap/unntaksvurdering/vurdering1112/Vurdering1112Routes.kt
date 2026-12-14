package no.nav.aap.unntaksvurdering.vurdering1112

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import no.nav.aap.komponenter.server.auth.bruker
import no.nav.aap.komponenter.server.auth.token
import no.nav.aap.tilgang.Rolle
import no.nav.aap.unntaksvurdering.ansatt.AnsattInfoGateway
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.plugins.svarFeil
import no.nav.aap.unntaksvurdering.relevans.Relevans1112
import no.nav.aap.unntaksvurdering.relevans.RelevansVurdering
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.tilgang.medTilgangForTrigger
import no.nav.aap.unntaksvurdering.tilgang.medTilgangTilArenasak
import no.nav.aap.unntaksvurdering.utils.AuditLog
import no.nav.aap.unntaksvurdering.tilgang.medTilgangTilBehandling
import no.nav.aap.unntaksvurdering.vilkar.BegrunnelseTilBrev
import no.nav.aap.unntaksvurdering.vilkar.VilkarVurdering
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

private const val MAKS_TEKSTLENGDE = 10_000

data class Vurdering1112Dto(
    val behandlingId: UUID,
    val arenasaksnummer: String,
    val status: Vurdering1112Status,
    val opprettetTid: LocalDateTime,
    /** Personen behandlingen gjelder. Bare satt for saksbehandlere som har tilgang til personen. */
    val person: PersonDto?,
    /** Hva innlogget bruker kan gjøre nå. `false` på begge betyr skrivebeskyttet visning. */
    val handlinger: HandlingerDto?,
    /** Satt når beslutter har sendt behandlingen tilbake. */
    val tilbakesending: TilbakesendingDto?,
)

/** Oversikt over behandlingene på en arenasak, eldste først. */
data class Behandlinger1112Dto(
    val arenasaksnummer: String,
    val person: PersonDto,
    val behandlinger: List<BehandlingOversiktDto>,
)
data class BehandlingOversiktDto(val behandlingId: UUID, val status: Vurdering1112Status, val opprettetTid: LocalDateTime)

/** `navn` er `null` når PDL ikke kjenner personen (f.eks. syntetiske personer i dev). */
data class PersonDto(val fødselsnummer: String, val navn: String?)

data class HandlingerDto(val kanVurdere: Boolean, val kanBeslutte: Boolean)
data class TilbakesendingDto(val kommentar: String?, val sendtAv: String, val tidspunkt: LocalDateTime)

data class BesluttRequest(val utfall: Beslutningsutfall, val kommentar: String?) {
    fun erGyldig(): Boolean = when (utfall) {
        Beslutningsutfall.GODKJENT -> (kommentar?.length ?: 0) <= MAKS_TEKSTLENGDE
        // Veileder må vite hva som skal rettes
        Beslutningsutfall.SENDT_TILBAKE -> !kommentar.isNullOrBlank() && kommentar.length <= MAKS_TEKSTLENGDE
    }
}

data class KonfliktResponse(val melding: String, val status: Vurdering1112Status)

data class SporingDto(val vurdertAv: VurdertAvDto, val besluttetAv: VurdertAvDto?)

/** Navn og enhet er `null` når oppslaget i NOM eller Norg2 feiler, og for automatiske vurderinger fra Kelvin. */
data class VurdertAvDto(
    val ident: String,
    val dato: LocalDate,
    val ansattnavn: String? = null,
    val enhetsnavn: String? = null,
)

data class RelevansVurderingDto(val relevans: Relevans1112, val begrunnelse: String?, val sporing: SporingDto)
data class RelevansGrunnlagDto(val vurdering: RelevansVurderingDto?)
data class LagreRelevansRequest(val relevans: Relevans1112, val begrunnelse: String?)

data class VilkarVurderingDto(
    val vilkårsvurdering: String,
    val erIArbeid: Boolean,
    val erNærVedÅØkeArbeidsevnen: Boolean?,
    val erNærVedÅKommeIArbeid: Boolean?,
    val deltarPåOpplæringstiltak: Boolean,
    val opplæringstiltakSluttdato: LocalDate?,
    val begrunnelseTilBrev: BegrunnelseTilBrev,
    val brevtekst: String,
    val sporing: SporingDto,
)

data class VilkarGrunnlagDto(val vurdering: VilkarVurderingDto?)

data class LagreVilkarRequest(
    val vilkårsvurdering: String,
    val erIArbeid: Boolean,
    val erNærVedÅØkeArbeidsevnen: Boolean?,
    val erNærVedÅKommeIArbeid: Boolean?,
    val deltarPåOpplæringstiltak: Boolean,
    val opplæringstiltakSluttdato: LocalDate?,
    val begrunnelseTilBrev: BegrunnelseTilBrev,
    val brevtekst: String,
) {
    /**
     * Første regel som brytes, eller `null` når requesten er gyldig. Spørsmålene om arbeidsevne og om å komme i
     * arbeid vises bare for hvert sitt svar på «Er brukeren i arbeid?», så det andre skal være tomt.
     */
    fun valideringsfeil(): String? = when {
        vilkårsvurdering.isBlank() || vilkårsvurdering.length > MAKS_TEKSTLENGDE ->
            "Vilkårsvurdering må fylles ut og kan ikke være lengre enn $MAKS_TEKSTLENGDE tegn"
        brevtekst.isBlank() || brevtekst.length > MAKS_TEKSTLENGDE ->
            "Brevtekst må fylles ut og kan ikke være lengre enn $MAKS_TEKSTLENGDE tegn"
        erIArbeid && erNærVedÅØkeArbeidsevnen == null ->
            "erNærVedÅØkeArbeidsevnen må besvares når brukeren er i arbeid"
        erIArbeid && erNærVedÅKommeIArbeid != null ->
            "erNærVedÅKommeIArbeid skal ikke besvares når brukeren er i arbeid"
        !erIArbeid && erNærVedÅKommeIArbeid == null ->
            "erNærVedÅKommeIArbeid må besvares når brukeren ikke er i arbeid"
        !erIArbeid && erNærVedÅØkeArbeidsevnen != null ->
            "erNærVedÅØkeArbeidsevnen skal ikke besvares når brukeren ikke er i arbeid"
        deltarPåOpplæringstiltak && opplæringstiltakSluttdato == null ->
            "opplæringstiltakSluttdato må oppgis når brukeren deltar på opplæringstiltak"
        !deltarPåOpplæringstiltak && opplæringstiltakSluttdato != null ->
            "opplæringstiltakSluttdato skal ikke oppgis når brukeren ikke deltar på opplæringstiltak"
        else -> null
    }
}

fun Route.vurdering1112Routes(
    vurdering1112Service: Vurdering1112Service,
    tilgangGateway: TilgangGateway,
    pdlGateway: PdlGateway,
    ansattInfoGateway: AnsattInfoGateway,
    tillatteTriggere: Set<String>,
) {
    route("/11-12/{saksnummer}") {
        post("/opprett") {
            medTilgangForTrigger(tillatteTriggere) {
                val saksnummer = Arenasaksnummer.fraString(call.parameters["saksnummer"])
                    ?: return@medTilgangForTrigger call.svarFeil(HttpStatusCode.BadRequest, UGYLDIG_SAKSNUMMER)
                when (val resultat = vurdering1112Service.opprett(saksnummer)) {
                    is OpprettResultat.Opprettet ->
                        call.respond(HttpStatusCode.Created, resultat.vurdering1112.tilDto())
                    is OpprettResultat.ÅpenBehandlingFinnes ->
                        call.respond(HttpStatusCode.OK, resultat.vurdering1112.tilDto())
                    OpprettResultat.SakFinnesIkkeIArena ->
                        call.svarFeil(HttpStatusCode.NotFound, "Fant ikke saken i Arena")
                }
            }
        }

        get {
            val saksnummer = call.parameters["saksnummer"]
            medTilgangTilArenasak(saksnummer, vurdering1112Service, tilgangGateway) { arenasaksnummer, behandlinger ->
                val oversikt = behandlinger.map { BehandlingOversiktDto(it.behandlingId, it.status, it.opprettetTid) }
                // Samme ident som tilgangen ble sjekket med: den nyeste behandlingen sin
                val person = hentPerson(behandlinger.last(), pdlGateway)
                call.respond(Behandlinger1112Dto(arenasaksnummer.verdi, person, oversikt))
            }
        }

        route("/{behandlingId}") {
            get {
                medBehandling(vurdering1112Service, tilgangGateway) { vurdering1112 ->
                    svarMedBehandling(vurdering1112, vurdering1112Service, tilgangGateway, pdlGateway)
                    AuditLog.logÅpnetSak(
                        saksbehandlerIdent = call.bruker().ident,
                        brukerFnr = vurdering1112.personident.verdi,
                        saksnummer = vurdering1112.arenasaksnummer.verdi
                    )
                }
            }

            get("/relevans") {
                medBehandling(vurdering1112Service, tilgangGateway) { vurdering1112 ->
                    call.respond(RelevansGrunnlagDto(vurdering1112Service.hentRelevans(vurdering1112)?.tilDto(ansattInfoGateway)))
                }
            }

            post("/relevans") {
                val request = call.receive<LagreRelevansRequest>()
                if ((request.begrunnelse?.length ?: 0) > MAKS_TEKSTLENGDE) {
                    return@post call.svarFeil(HttpStatusCode.BadRequest, "Begrunnelsen er for lang")
                }
                medBehandling(vurdering1112Service, tilgangGateway) { vurdering1112 ->
                    val vurdering = RelevansVurdering(
                        relevans = request.relevans,
                        begrunnelse = request.begrunnelse?.takeIf { it.isNotBlank() },
                        sporing = Sporing(vurdertAv = call.bruker().ident, opprettetTid = LocalDateTime.now()),
                    )
                    if (!harVeilederrolle(tilgangGateway)) {
                        return@medBehandling call.svarFeil(HttpStatusCode.Forbidden, MANGLER_VEILEDERROLLE)
                    }
                    svarPåLagring(vurdering1112Service.lagreRelevans(vurdering1112, vurdering)) {
                        RelevansGrunnlagDto(vurdering1112Service.hentRelevans(vurdering1112)?.tilDto(ansattInfoGateway))
                    }
                }
            }

            get("/vilkar") {
                medBehandling(vurdering1112Service, tilgangGateway) { vurdering1112 ->
                    call.respond(VilkarGrunnlagDto(vurdering1112Service.hentVilkår(vurdering1112)?.tilDto(ansattInfoGateway)))
                }
            }

            post("/vilkar") {
                val request = call.receive<LagreVilkarRequest>()
                request.valideringsfeil()?.let { return@post call.svarFeil(HttpStatusCode.BadRequest, it) }
                medBehandling(vurdering1112Service, tilgangGateway) { vurdering1112 ->
                    if (!harVeilederrolle(tilgangGateway)) {
                        return@medBehandling call.svarFeil(HttpStatusCode.Forbidden, MANGLER_VEILEDERROLLE)
                    }
                    val vurdering = request.tilDomene(call.bruker().ident)
                    svarPåLagring(vurdering1112Service.lagreVilkår(vurdering1112, vurdering)) {
                        VilkarGrunnlagDto(vurdering1112Service.hentVilkår(vurdering1112)?.tilDto(ansattInfoGateway))
                    }
                    AuditLog.logVurdering(
                        saksbehandlerIdent = call.bruker().ident,
                        brukerFnr = vurdering1112.personident.verdi,
                        saksnummer = vurdering1112.arenasaksnummer.verdi,
                    )
                }
            }

            post("/beslutt") {
                val request = call.receive<BesluttRequest>()
                if (!request.erGyldig()) {
                    return@post call.svarFeil(HttpStatusCode.BadRequest, "Kommentar er påkrevd når behandlingen sendes tilbake")
                }
                val kommentar = request.kommentar?.trim()?.takeIf { it.isNotEmpty() }

                medBehandling(vurdering1112Service, tilgangGateway) { vurdering1112 ->
                    // Som FATTE_VEDTAK i behandlingsflyt: bare saksbehandlere med beslutterrollen (NAY) kan beslutte
                    if (Rolle.BESLUTTER !in tilgangGateway.hentRoller(call.token())) {
                        return@medBehandling call.svarFeil(HttpStatusCode.Forbidden, "Krever beslutterrollen")
                    }
                    val beslutter = call.bruker().ident
                    val resultat = when (request.utfall) {
                        Beslutningsutfall.GODKJENT -> vurdering1112Service.godkjenn(vurdering1112, beslutter, call.token())
                        Beslutningsutfall.SENDT_TILBAKE ->
                            vurdering1112Service.sendTilbake(vurdering1112, beslutter, requireNotNull(kommentar))
                    }
                    when (resultat) {
                        // Svarer med behandlingen slik den er nå, så frontend får ny status og nye handlinger
                        BesluttResultat.Utført -> {
                            svarMedBehandling(
                                requireNotNull(vurdering1112Service.hent(vurdering1112.behandlingId)),
                                vurdering1112Service,
                                tilgangGateway,
                                pdlGateway,
                            )
                            AuditLog.logBeslutting(
                                saksbehandlerIdent = beslutter,
                                brukerFnr = vurdering1112.personident.verdi,
                                saksnummer = vurdering1112.arenasaksnummer.verdi,
                            )
                        }
                        is BesluttResultat.IkkeTilBeslutning -> call.respond(
                            HttpStatusCode.Conflict,
                            KonfliktResponse("Behandlingen er ikke klar til beslutning", resultat.status),
                        )
                        BesluttResultat.SammeSomVurderte ->
                            call.svarFeil(HttpStatusCode.Forbidden, "Du kan ikke beslutte en vurdering du har gjort selv")
                        BesluttResultat.ManglerArenaSakId -> call.svarFeil(
                            HttpStatusCode.Conflict,
                            "Behandlingen mangler Arenas sakId og kan ikke journalføres. Opprett en ny behandling.",
                        )
                        BesluttResultat.ArkiveringFeilet -> call.svarFeil(
                            HttpStatusCode.BadGateway,
                            "Kunne ikke arkivere vurderingen i Joark. Beslutningen er ikke lagret. Prøv igjen senere.",
                        )
                        BesluttResultat.ManglerAnsattinfo -> call.svarFeil(
                            HttpStatusCode.BadGateway,
                            "Kunne ikke hente navn og enhet for de som har vurdert og besluttet. Prøv igjen senere.",
                        )
                    }
                }
            }
        }
    }
}

private suspend fun RoutingContext.medBehandling(
    vurdering1112Service: Vurdering1112Service,
    tilgangGateway: TilgangGateway,
    block: suspend RoutingContext.(Vurdering1112) -> Unit,
) = medTilgangTilBehandling(
    call.parameters["saksnummer"], call.parameters["behandlingId"], vurdering1112Service, tilgangGateway, block,
)

// Vurderinger gjøres av veileder på Nav-kontoret (lokalkontor). Beslutter (NAY) har en egen rolle.
private suspend fun RoutingContext.harVeilederrolle(tilgangGateway: TilgangGateway): Boolean =
    Rolle.SAKSBEHANDLER_OPPFOLGING in tilgangGateway.hentRoller(call.token())

private const val UGYLDIG_SAKSNUMMER = "Saksnummer må ha formatet år-løpenummer"
private const val MANGLER_VEILEDERROLLE = "Krever veilederrollen (saksbehandler oppfølging)"

private suspend fun RoutingContext.svarMedBehandling(
    vurdering1112: Vurdering1112,
    vurdering1112Service: Vurdering1112Service,
    tilgangGateway: TilgangGateway,
    pdlGateway: PdlGateway,
) {
    val roller = tilgangGateway.hentRoller(call.token())
    val handlinger = vurdering1112Service.handlinger(vurdering1112, call.bruker().ident, roller)
    val tilbakesending = vurdering1112Service.hentTilbakesending(vurdering1112)
    val person = hentPerson(vurdering1112, pdlGateway)
    call.respond(vurdering1112.tilDto(person, handlinger, tilbakesending))
}

private suspend fun hentPerson(vurdering1112: Vurdering1112, pdlGateway: PdlGateway) = PersonDto(
    fødselsnummer = vurdering1112.personident.verdi,
    navn = pdlGateway.hentNavn(vurdering1112.personident)?.fulltNavn,
)

/**
 * Svarer 201 med [grunnlag] slik det er etter lagring, eller 409 når behandlingen ikke kan endres.
 */
private suspend fun RoutingContext.svarPåLagring(
    resultat: LagreResultat,
    grunnlag: suspend () -> Any,
) = when (resultat) {
    LagreResultat.Lagret -> call.respond(HttpStatusCode.Created, grunnlag())
    is LagreResultat.IkkeRedigerbar -> call.respond(
        HttpStatusCode.Conflict,
        KonfliktResponse("Vurderingene kan ikke endres mens behandlingen har status ${resultat.status}", resultat.status),
    )
}

// Triggeren får ikke person eller handlinger; de er bare for saksbehandlere som har fått sjekket tilgang
private fun Vurdering1112.tilDto(
    person: PersonDto? = null,
    handlinger: Handlinger? = null,
    tilbakesending: Beslutning? = null,
) =
    Vurdering1112Dto(
        behandlingId = behandlingId,
        arenasaksnummer = arenasaksnummer.verdi,
        status = status,
        opprettetTid = opprettetTid,
        person = person,
        handlinger = handlinger?.let { HandlingerDto(it.kanVurdere, it.kanBeslutte) },
        tilbakesending = tilbakesending?.let { TilbakesendingDto(it.kommentar, it.besluttetAv, it.tidspunkt) },
    )

private suspend fun Sporing.tilDto(ansattInfoGateway: AnsattInfoGateway) = SporingDto(
    vurdertAv = vurdertAvDto(vurdertAv, opprettetTid, ansattInfoGateway),
    besluttetAv = besluttetAv?.let { ident ->
        vurdertAvDto(ident, requireNotNull(besluttetTid), ansattInfoGateway)
    },
)

private suspend fun vurdertAvDto(ident: String, tidspunkt: LocalDateTime, ansattInfoGateway: AnsattInfoGateway) =
    // Kelvin er ikke en ansatt og finnes ikke i NOM
    if (ident == VurdertAv.KELVIN) {
        VurdertAvDto(ident, tidspunkt.toLocalDate())
    } else {
        val ansatt = ansattInfoGateway.hentNavnOgEnhet(ident)
        VurdertAvDto(ident, tidspunkt.toLocalDate(), ansatt?.navn, ansatt?.enhetsnavn)
    }

private suspend fun RelevansVurdering.tilDto(ansattInfoGateway: AnsattInfoGateway) =
    RelevansVurderingDto(relevans, begrunnelse, sporing.tilDto(ansattInfoGateway))

private suspend fun VilkarVurdering.tilDto(ansattInfoGateway: AnsattInfoGateway) = VilkarVurderingDto(
    vilkårsvurdering, erIArbeid, erNærVedÅØkeArbeidsevnen, erNærVedÅKommeIArbeid, deltarPåOpplæringstiltak,
    opplæringstiltakSluttdato, begrunnelseTilBrev, brevtekst, sporing.tilDto(ansattInfoGateway),
)

private fun LagreVilkarRequest.tilDomene(vurdertAv: String) = VilkarVurdering(
    vilkårsvurdering, erIArbeid, erNærVedÅØkeArbeidsevnen, erNærVedÅKommeIArbeid, deltarPåOpplæringstiltak,
    opplæringstiltakSluttdato, begrunnelseTilBrev, brevtekst, Sporing(vurdertAv, LocalDateTime.now()),
)
