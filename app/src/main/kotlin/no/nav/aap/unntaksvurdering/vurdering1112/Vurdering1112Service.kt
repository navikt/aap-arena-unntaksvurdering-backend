package no.nav.aap.unntaksvurdering.vurdering1112

import kotlinx.coroutines.CancellationException
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.tilgang.Rolle
import no.nav.aap.unntaksvurdering.ansatt.AnsattInfoGateway
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.arkivering.DokarkivGateway
import no.nav.aap.unntaksvurdering.arkivering.arkiver
import no.nav.aap.unntaksvurdering.arkivering.lagArkivdokument
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGateway
import no.nav.aap.unntaksvurdering.oppgave.Vurdering1112OppdatertHendelse
import no.nav.aap.unntaksvurdering.oppgave.Vurdering1112Retur
import no.nav.aap.unntaksvurdering.oppgave.tilOppgavestatus
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.relevans.Relevans1112
import no.nav.aap.unntaksvurdering.relevans.RelevansRepository
import no.nav.aap.unntaksvurdering.relevans.RelevansVurdering
import no.nav.aap.unntaksvurdering.vilkar.VilkarRepository
import no.nav.aap.unntaksvurdering.vilkar.VilkarVurdering
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDateTime
import java.util.UUID

sealed interface OpprettResultat {
    data class Opprettet(val vurdering1112: Vurdering1112) : OpprettResultat
    data class ÅpenBehandlingFinnes(val vurdering1112: Vurdering1112) : OpprettResultat
    data object SakFinnesIkkeIArena : OpprettResultat
}

sealed interface LagreResultat {
    data object Lagret : LagreResultat
    data class IkkeRedigerbar(val status: Vurdering1112Status) : LagreResultat
}

sealed interface BesluttResultat {
    data object Utført : BesluttResultat
    data class IkkeTilBeslutning(val status: Vurdering1112Status) : BesluttResultat
    data object SammeSomVurderte : BesluttResultat

    /** Behandlingen mangler Arenas sakId (opprettet før den ble lagret), så den kan ikke journalføres på saken. */
    data object ManglerArenaSakId : BesluttResultat

    /** Navn eller enhet for en ansatt kunne ikke hentes. Dokumentet skal ikke arkiveres uten hvem som gjorde hva. */
    data object ManglerAnsattinfo : BesluttResultat

    /** Journalføringen feilet. Ingenting er lagret, og beslutter kan prøve igjen. */
    data object ArkiveringFeilet : BesluttResultat
}

/**
 * Hva innlogget bruker kan gjøre på behandlingen nå. Regnes ut her, så frontend ikke trenger å kjenne reglene.
 */
data class Handlinger(val kanVurdere: Boolean, val kanBeslutte: Boolean)

private val logger = LoggerFactory.getLogger(Vurdering1112Service::class.java)

// SQLState i Postgres for brudd på unik-constraint
private const val UNIK_CONSTRAINT_BRUDD = "23505"

private val HAR_VÆRT_TIL_BESLUTNING = setOf(
    Vurdering1112Status.TIL_BESLUTNING,
    Vurdering1112Status.SENDT_TILBAKE,
    Vurdering1112Status.BESLUTTET,
)

class Vurdering1112Service(
    private val database: Database,
    private val arenaoppslagGateway: ArenaoppslagGateway,
    private val pdlGateway: PdlGateway,
    private val ansattInfoGateway: AnsattInfoGateway,
    private val dokarkivGateway: DokarkivGateway,
    private val oppgaveGateway: OppgaveGateway,
) {
    suspend fun hent(behandlingId: UUID): Vurdering1112? =
        database.transaksjon { con -> Vurdering1112Repository(con).hent(behandlingId) }

    suspend fun hentAlle(arenasaksnummer: Arenasaksnummer): List<Vurdering1112> =
        database.transaksjon { con -> Vurdering1112Repository(con).hentAlle(arenasaksnummer) }

    /**
     * Oppretter ny behandling når [sjekkKanOpprette] godtar det.
     * Ny behandling får automatisk relevansvurdering [Relevans1112.JA] fra [VurdertAv.KELVIN].
     */
    suspend fun opprett(arenasaksnummer: Arenasaksnummer): OpprettResultat {
        sjekkKanOpprette(arenasaksnummer)?.let { return it }

        // Hentes før transaksjonen, så vi ikke holder en connection mens vi venter på arenaoppslag
        val arenaSak = arenaoppslagGateway.hentSak(arenasaksnummer)
            ?: return OpprettResultat.SakFinnesIkkeIArena

        return try {
            val behandlingId = database.transaksjon { con ->
                val nå = LocalDateTime.now()
                val repository = Vurdering1112Repository(con)
                val behandlingId = repository.opprett(arenasaksnummer, arenaSak.personident, arenaSak.sakId, nå)
                val id = requireNotNull(repository.hent(behandlingId)).id
                RelevansRepository(con).lagre(
                    id,
                    RelevansVurdering(Relevans1112.JA, begrunnelse = null, Sporing(VurdertAv.KELVIN, nå)),
                )
                oppdaterOppgave(con, id)
                behandlingId
            }
            OpprettResultat.Opprettet(requireNotNull(hent(behandlingId)))
        } catch (e: SQLException) {
            // To samtidige kall for samme arenasak: databasen stopper det ene, og vi svarer med den som ble laget
            if (e.sqlState != UNIK_CONSTRAINT_BRUDD) throw e
            requireNotNull(sjekkKanOpprette(arenasaksnummer))
        }
    }

    /**
     * Avslag når saken ikke kan få en ny behandling, ellers `null`. Nye vilkår for opprettelse (f.eks. tilstanden
     * til saken i Arena) legges til her.
     */
    private suspend fun sjekkKanOpprette(arenasaksnummer: Arenasaksnummer): OpprettResultat? {
        hentAlle(arenasaksnummer).firstOrNull { !it.status.erAvsluttet }
            ?.let { return OpprettResultat.ÅpenBehandlingFinnes(it) }
        return null
    }

    suspend fun hentRelevans(vurdering1112: Vurdering1112): RelevansVurdering? =
        database.transaksjon { con -> RelevansRepository(con).hentAktiv(vurdering1112.id) }

    suspend fun hentVilkår(vurdering1112: Vurdering1112): VilkarVurdering? =
        database.transaksjon { con -> VilkarRepository(con).hentAktiv(vurdering1112.id) }

    /**
     * Siste tilbakesending fra beslutter, når behandlingen er sendt tilbake. Ellers `null`.
     */
    suspend fun hentTilbakesending(vurdering1112: Vurdering1112): Beslutning? =
        if (vurdering1112.status != Vurdering1112Status.SENDT_TILBAKE) null
        else database.transaksjon { con -> BeslutningRepository(con).hentSiste(vurdering1112.id) }

    suspend fun handlinger(vurdering1112: Vurdering1112, navIdent: String, roller: Set<Rolle>): Handlinger =
        database.transaksjon { con ->
            Handlinger(
                kanVurdere = vurdering1112.status.kanVurderes && Rolle.SAKSBEHANDLER_OPPFOLGING in roller,
                kanBeslutte = vurdering1112.status.kanBesluttes &&
                    Rolle.BESLUTTER in roller &&
                    navIdent !in vurdertAv(con, vurdering1112.id),
            )
        }

    /**
     * Er 11-12 ikke relevant, skal vilkårene ikke vurderes og behandlingen ikke til beslutter: en tidligere
     * vilkårsvurdering gjøres inaktiv, og behandlingen får [Vurdering1112Status.AVSLUTTET]. Gjelder også etter tilbakesending.
     */
    suspend fun lagreRelevans(vurdering1112: Vurdering1112, vurdering: RelevansVurdering): LagreResultat =
        database.transaksjon { con ->
            val repository = Vurdering1112Repository(con)
            val låst = repository.hentOgLås(vurdering1112.id)
            if (!låst.status.kanVurderes) return@transaksjon LagreResultat.IkkeRedigerbar(låst.status)

            RelevansRepository(con).lagre(låst.id, vurdering)
            if (!vurdering.relevans.erRelevant) {
                VilkarRepository(con).deaktiver(låst.id)
                repository.oppdaterStatus(låst.id, Vurdering1112Status.AVSLUTTET)
                oppdaterOppgave(con, låst.id)
            }
            LagreResultat.Lagret
        }

    /**
     * Lagring av vilkårsvurderingen sender behandlingen til beslutter, også etter en tilbakesending. Relevans er alltid `JA`
     * her: NEI avslutter behandlingen, så den ikke kan vurderes mer.
     */
    suspend fun lagreVilkår(vurdering1112: Vurdering1112, vurdering: VilkarVurdering): LagreResultat =
        database.transaksjon { con ->
            val repository = Vurdering1112Repository(con)
            val låst = repository.hentOgLås(vurdering1112.id)
            if (!låst.status.kanVurderes) return@transaksjon LagreResultat.IkkeRedigerbar(låst.status)

            VilkarRepository(con).lagre(låst.id, vurdering)
            repository.oppdaterStatus(låst.id, Vurdering1112Status.TIL_BESLUTNING)
            oppdaterOppgave(con, låst.id)
            LagreResultat.Lagret
        }

    /**
     * Beslutter godkjenner de aktive vurderingene. Rollen sjekkes i ruten; her sjekkes tilstand og fire øyne.
     *
     * De aktive vurderingene journalføres i Joark (PDF/A og JSON) før beslutningen lagres, i samme transaksjon.
     * Feiler journalføringen, rulles alt tilbake og beslutter kan prøve igjen. Feiler lagringen etter at Joark har
     * svart, stopper duplikatkontrollen på behandlingId en dobbel journalpost ved neste forsøk.
     */
    suspend fun godkjenn(vurdering1112: Vurdering1112, beslutter: String, token: OidcToken): BesluttResultat {
        // Oppslag før transaksjonen, så vi ikke holder en connection mens vi venter på PDL, NOM og Norg2
        val identer = database.transaksjon { con -> vurdertAv(con, vurdering1112.id) } + beslutter
        val ansatte = identer.mapNotNull { ident -> ansattInfoGateway.hentNavnOgEnhet(ident)?.let { ident to it } }.toMap()
        val brukerNavn = pdlGateway.hentNavn(vurdering1112.personident)?.fulltNavn

        return database.transaksjon { con ->
            val låst = Vurdering1112Repository(con).hentOgLås(vurdering1112.id)
            sjekkKanBeslutte(con, låst, beslutter)?.let { return@transaksjon it }
            val arenaSakId = låst.arenaSakId ?: return@transaksjon BesluttResultat.ManglerArenaSakId

            val nå = LocalDateTime.now()
            val relevans = checkNotNull(RelevansRepository(con).hentAktiv(låst.id)) { "Mangler relevans" }
            val vilkår = checkNotNull(VilkarRepository(con).hentAktiv(låst.id)) { "Mangler vilkårsvurdering" }
            val dokument = lagArkivdokument(låst, arenaSakId, brukerNavn, relevans, vilkår, beslutter, nå, ansatte)
            val enhetsnummer = ansatte[beslutter]?.enhetsnummer
            if (dokument == null || enhetsnummer == null) return@transaksjon BesluttResultat.ManglerAnsattinfo

            try {
                val journalpost = dokarkivGateway.arkiver(dokument, enhetsnummer, token)
                if (!journalpost.journalpostferdigstilt) {
                    logger.warn("11-12-vurdering journalført uten ferdigstilling, journalpostId={}", journalpost.journalpostId)
                }
                logger.info(
                    "Journalførte 11-12-vurdering, journalpostId={}, duplikat={}",
                    journalpost.journalpostId, journalpost.duplikat,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Kunne ikke journalføre 11-12-vurdering, behandlingId=${låst.behandlingId}", e)
                return@transaksjon BesluttResultat.ArkiveringFeilet
            }

            RelevansRepository(con).beslutt(vurdering1112.id, beslutter, nå)
            VilkarRepository(con).beslutt(vurdering1112.id, beslutter, nå)
            BeslutningRepository(con).lagre(
                vurdering1112.id,
                Beslutning(Beslutningsutfall.GODKJENT, kommentar = null, besluttetAv = beslutter, tidspunkt = nå),
            )
            Vurdering1112Repository(con).oppdaterStatus(vurdering1112.id, Vurdering1112Status.BESLUTTET)
            oppdaterOppgave(con, vurdering1112.id)
            BesluttResultat.Utført
        }
    }

    /**
     * Beslutter sender tilbake til veileder med kommentar. Vurderingene blir ikke besluttet, og veileder må lagre
     * ny vilkårsvurdering før behandlingen kan besluttes igjen.
     */
    suspend fun sendTilbake(vurdering1112: Vurdering1112, beslutter: String, kommentar: String): BesluttResultat =
        database.transaksjon { con ->
            val låst = Vurdering1112Repository(con).hentOgLås(vurdering1112.id)
            sjekkKanBeslutte(con, låst, beslutter)?.let { return@transaksjon it }

            BeslutningRepository(con).lagre(
                vurdering1112.id,
                Beslutning(Beslutningsutfall.SENDT_TILBAKE, kommentar, beslutter, LocalDateTime.now()),
            )
            Vurdering1112Repository(con).oppdaterStatus(vurdering1112.id, Vurdering1112Status.SENDT_TILBAKE)
            oppdaterOppgave(con, vurdering1112.id)
            BesluttResultat.Utført
        }

    /**
     * Sender tilstanden etter endringen til aap-oppgave som siste steg i transaksjonen. Feiler kallet, rulles
     * endringen tilbake, så behandlingen og oppgaven ikke kommer i utakt. Behandlingen er låst til vi er ferdige, så
     * hendelsene for samme behandling kommer i riktig rekkefølge.
     */
    private suspend fun oppdaterOppgave(con: Connection, vurdering1112Id: Long) {
        oppgaveGateway.oppdater(lagOppgavehendelse(con, vurdering1112Id))
    }

    private fun lagOppgavehendelse(con: Connection, vurdering1112Id: Long): Vurdering1112OppdatertHendelse {
        val vurdering1112 = Vurdering1112Repository(con).hentOgLås(vurdering1112Id)
        // Bare lagret vilkårsvurdering sender behandlingen til beslutter. Relevans NEI avslutter den uten beslutter.
        val sendtTilBeslutning = VilkarRepository(con).hentAktiv(vurdering1112Id)?.sporing
            ?.takeIf { vurdering1112.status in HAR_VÆRT_TIL_BESLUTNING }
        val retur = if (vurdering1112.status != Vurdering1112Status.SENDT_TILBAKE) null
        else BeslutningRepository(con).hentSiste(vurdering1112Id)
            ?.let { Vurdering1112Retur(it.besluttetAv, it.kommentar, it.tidspunkt) }

        return Vurdering1112OppdatertHendelse(
            referanse = vurdering1112.behandlingId,
            arenasaksnummer = vurdering1112.arenasaksnummer.verdi,
            personIdent = vurdering1112.personident.verdi,
            opprettetTidspunkt = vurdering1112.opprettetTid,
            status = vurdering1112.status.tilOppgavestatus(),
            sendtTilBeslutningAv = sendtTilBeslutning?.vurdertAv,
            sendtTilBeslutningTidspunkt = sendtTilBeslutning?.opprettetTid,
            retur = retur,
            vurdertAv = vurdertAv(con, vurdering1112Id).sorted(),
        )
    }

    /**
     * Avslag på den låste behandlingen, eller `null` hvis beslutter kan gå videre.
     */
    private fun sjekkKanBeslutte(con: Connection, låst: Vurdering1112, beslutter: String): BesluttResultat? {
        if (!låst.status.kanBesluttes) return BesluttResultat.IkkeTilBeslutning(låst.status)
        if (beslutter in vurdertAv(con, låst.id)) return BesluttResultat.SammeSomVurderte
        return null
    }

    // Fire øyne: hvem som har gjort de aktive vurderingene. Kelvin teller ikke som person.
    private fun vurdertAv(con: Connection, vurdering1112Id: Long): Set<String> = setOfNotNull(
        RelevansRepository(con).hentAktiv(vurdering1112Id)?.sporing?.vurdertAv,
        VilkarRepository(con).hentAktiv(vurdering1112Id)?.sporing?.vurdertAv,
    ) - VurdertAv.KELVIN
}
