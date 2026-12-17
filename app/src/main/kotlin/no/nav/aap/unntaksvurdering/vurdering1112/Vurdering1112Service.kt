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
    data class Opprettet(val behandling: Behandling1112) : OpprettResultat
    data class ÅpenBehandlingFinnes(val behandling: Behandling1112) : OpprettResultat
    data object SakFinnesIkkeIArena : OpprettResultat
}

sealed interface LagreResultat {
    data object Lagret : LagreResultat
    data class IkkeRedigerbar(val status: Behandling1112Status) : LagreResultat
}

sealed interface BesluttResultat {
    data object Utført : BesluttResultat
    data class IkkeTilBeslutning(val status: Behandling1112Status) : BesluttResultat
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
    Behandling1112Status.TIL_BESLUTNING,
    Behandling1112Status.SENDT_TILBAKE,
    Behandling1112Status.BESLUTTET,
)

class Vurdering1112Service(
    private val database: Database,
    private val arenaoppslagGateway: ArenaoppslagGateway,
    private val pdlGateway: PdlGateway,
    private val ansattInfoGateway: AnsattInfoGateway,
    private val dokarkivGateway: DokarkivGateway,
    private val oppgaveGateway: OppgaveGateway,
) {
    suspend fun hent(behandlingId: UUID): Behandling1112? =
        database.transaksjon { con -> Behandling1112Repository(con).hent(behandlingId) }

    suspend fun hentAlle(arenasaksnummer: Arenasaksnummer): List<Behandling1112> =
        database.transaksjon { con -> Behandling1112Repository(con).hentAlle(arenasaksnummer) }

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
                val repository = Behandling1112Repository(con)
                val behandlingId = repository.opprett(arenasaksnummer, arenaSak.personident, arenaSak.sakId, nå)
                RelevansRepository(con).lagre(
                    behandlingId,
                    RelevansVurdering(Relevans1112.JA, begrunnelse = null, Sporing(VurdertAv.KELVIN, nå)),
                )
                oppdaterOppgave(con, behandlingId)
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

    suspend fun hentRelevans(behandling: Behandling1112): RelevansVurdering? =
        database.transaksjon { con -> RelevansRepository(con).hentAktiv(behandling.behandlingId) }

    suspend fun hentVilkår(behandling: Behandling1112): VilkarVurdering? =
        database.transaksjon { con -> VilkarRepository(con).hentAktiv(behandling.behandlingId) }

    /**
     * Siste tilbakesending fra beslutter, når behandlingen er sendt tilbake. Ellers `null`.
     */
    suspend fun hentTilbakesending(behandling: Behandling1112): Beslutning? =
        if (behandling.status != Behandling1112Status.SENDT_TILBAKE) null
        else database.transaksjon { con -> BeslutningRepository(con).hentSiste(behandling.behandlingId) }

    suspend fun handlinger(behandling: Behandling1112, navIdent: String, roller: Set<Rolle>): Handlinger =
        database.transaksjon { con ->
            Handlinger(
                kanVurdere = behandling.status.kanVurderes && Rolle.SAKSBEHANDLER_OPPFOLGING in roller,
                kanBeslutte = behandling.status.kanBesluttes &&
                    Rolle.BESLUTTER in roller &&
                    navIdent !in vurdertAv(con, behandling.behandlingId),
            )
        }

    /**
     * Er 11-12 ikke relevant, skal vilkårene ikke vurderes og behandlingen ikke til beslutter: en tidligere
     * vilkårsvurdering gjøres inaktiv, og behandlingen får [Behandling1112Status.AVSLUTTET]. Gjelder også etter tilbakesending.
     */
    suspend fun lagreRelevans(behandling: Behandling1112, vurdering: RelevansVurdering): LagreResultat =
        database.transaksjon { con ->
            val repository = Behandling1112Repository(con)
            val låstBehandling = repository.hentOgLåsForOppdatering(behandling.behandlingId)
            if (!låstBehandling.status.kanVurderes) return@transaksjon LagreResultat.IkkeRedigerbar(låstBehandling.status)

            RelevansRepository(con).lagre(låstBehandling.behandlingId, vurdering)
            if (!vurdering.relevans.erRelevant) {
                VilkarRepository(con).deaktiver(låstBehandling.behandlingId)
                repository.oppdaterStatus(låstBehandling.behandlingId, Behandling1112Status.AVSLUTTET)
                oppdaterOppgave(con, låstBehandling.behandlingId)
            }
            LagreResultat.Lagret
        }

    /**
     * Lagring av vilkårsvurderingen sender behandlingen til beslutter, også etter en tilbakesending. Relevans er alltid `JA`
     * her: NEI avslutter behandlingen, så den ikke kan vurderes mer.
     */
    suspend fun lagreVilkår(behandling: Behandling1112, vurdering: VilkarVurdering): LagreResultat =
        database.transaksjon { con ->
            val repository = Behandling1112Repository(con)
            val låstBehandling = repository.hentOgLåsForOppdatering(behandling.behandlingId)
            if (!låstBehandling.status.kanVurderes) return@transaksjon LagreResultat.IkkeRedigerbar(låstBehandling.status)

            VilkarRepository(con).lagre(låstBehandling.behandlingId, vurdering)
            repository.oppdaterStatus(låstBehandling.behandlingId, Behandling1112Status.TIL_BESLUTNING)
            oppdaterOppgave(con, låstBehandling.behandlingId)
            LagreResultat.Lagret
        }

    /**
     * Beslutter godkjenner de aktive vurderingene. Rollen sjekkes i ruten; her sjekkes tilstand og fire øyne.
     *
     * De aktive vurderingene journalføres i Joark (PDF/A og JSON) før beslutningen lagres, i samme transaksjon.
     * Feiler journalføringen, rulles alt tilbake og beslutter kan prøve igjen. Feiler lagringen etter at Joark har
     * svart, stopper duplikatkontrollen på behandlingId en dobbel journalpost ved neste forsøk.
     */
    suspend fun godkjenn(behandling: Behandling1112, beslutter: String, token: OidcToken): BesluttResultat {
        // Oppslag før transaksjonen, så vi ikke holder en connection mens vi venter på PDL, NOM og Norg2
        val identer = database.transaksjon { con -> vurdertAv(con, behandling.behandlingId) } + beslutter
        val ansatte = identer.mapNotNull { ident -> ansattInfoGateway.hentNavnOgEnhet(ident)?.let { ident to it } }.toMap()
        val brukerNavn = pdlGateway.hentNavn(behandling.personident)?.fulltNavn

        return database.transaksjon { con ->
            val låstBehandling = Behandling1112Repository(con).hentOgLåsForOppdatering(behandling.behandlingId)
            sjekkKanBeslutte(con, låstBehandling, beslutter)?.let { return@transaksjon it }
            val arenaSakId = låstBehandling.arenaSakId ?: return@transaksjon BesluttResultat.ManglerArenaSakId

            val nå = LocalDateTime.now()
            val relevans = checkNotNull(RelevansRepository(con).hentAktiv(låstBehandling.behandlingId)) { "Mangler relevans" }
            val vilkår = checkNotNull(VilkarRepository(con).hentAktiv(låstBehandling.behandlingId)) { "Mangler vilkårsvurdering" }
            val dokument = lagArkivdokument(låstBehandling, arenaSakId, brukerNavn, relevans, vilkår, beslutter, nå, ansatte)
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
                logger.error("Kunne ikke journalføre 11-12-vurdering, behandlingId=${låstBehandling.behandlingId}", e)
                return@transaksjon BesluttResultat.ArkiveringFeilet
            }

            RelevansRepository(con).beslutt(behandling.behandlingId, beslutter, nå)
            VilkarRepository(con).beslutt(behandling.behandlingId, beslutter, nå)
            BeslutningRepository(con).lagre(
                behandling.behandlingId,
                Beslutning(Beslutningsutfall.GODKJENT, kommentar = null, besluttetAv = beslutter, tidspunkt = nå),
            )
            Behandling1112Repository(con).oppdaterStatus(behandling.behandlingId, Behandling1112Status.BESLUTTET)
            oppdaterOppgave(con, behandling.behandlingId)
            BesluttResultat.Utført
        }
    }

    /**
     * Beslutter sender tilbake til veileder med kommentar. Vurderingene blir ikke besluttet, og veileder må lagre
     * ny vilkårsvurdering før behandlingen kan besluttes igjen.
     */
    suspend fun sendTilbake(behandling: Behandling1112, beslutter: String, kommentar: String): BesluttResultat =
        database.transaksjon { con ->
            val låstBehandling = Behandling1112Repository(con).hentOgLåsForOppdatering(behandling.behandlingId)
            sjekkKanBeslutte(con, låstBehandling, beslutter)?.let { return@transaksjon it }

            BeslutningRepository(con).lagre(
                behandling.behandlingId,
                Beslutning(Beslutningsutfall.SENDT_TILBAKE, kommentar, beslutter, LocalDateTime.now()),
            )
            Behandling1112Repository(con).oppdaterStatus(behandling.behandlingId, Behandling1112Status.SENDT_TILBAKE)
            oppdaterOppgave(con, behandling.behandlingId)
            BesluttResultat.Utført
        }

    /**
     * Sender tilstanden etter endringen til aap-oppgave som siste steg i transaksjonen. Feiler kallet, rulles
     * endringen tilbake, så behandlingen og oppgaven ikke kommer i utakt. Behandlingsraden er låst til vi er ferdige, så
     * hendelsene for samme behandling kommer i riktig rekkefølge.
     */
    private suspend fun oppdaterOppgave(con: Connection, behandlingId: UUID) {
        oppgaveGateway.oppdater(lagOppgavehendelse(con, behandlingId))
    }

    private fun lagOppgavehendelse(con: Connection, behandlingId: UUID): Vurdering1112OppdatertHendelse {
        val låstBehandling = Behandling1112Repository(con).hentOgLåsForOppdatering(behandlingId)
        // Bare lagret vilkårsvurdering sender behandlingen til beslutter. Relevans NEI avslutter den uten beslutter.
        val sendtTilBeslutning = VilkarRepository(con).hentAktiv(behandlingId)?.sporing
            ?.takeIf { låstBehandling.status in HAR_VÆRT_TIL_BESLUTNING }
        val retur = if (låstBehandling.status != Behandling1112Status.SENDT_TILBAKE) null
        else BeslutningRepository(con).hentSiste(behandlingId)
            ?.let { Vurdering1112Retur(it.besluttetAv, it.kommentar, it.tidspunkt) }

        return Vurdering1112OppdatertHendelse(
            referanse = låstBehandling.behandlingId,
            arenasaksnummer = låstBehandling.arenasaksnummer.verdi,
            personIdent = låstBehandling.personident.verdi,
            opprettetTidspunkt = låstBehandling.opprettetTid,
            status = låstBehandling.status.tilOppgavestatus(),
            sendtTilBeslutningAv = sendtTilBeslutning?.vurdertAv,
            sendtTilBeslutningTidspunkt = sendtTilBeslutning?.opprettetTid,
            retur = retur,
            vurdertAv = vurdertAv(con, behandlingId).sorted(),
        )
    }

    /**
     * Avslag på den låste behandlingen, eller `null` hvis beslutter kan gå videre.
     */
    private fun sjekkKanBeslutte(con: Connection, låstBehandling: Behandling1112, beslutter: String): BesluttResultat? {
        if (!låstBehandling.status.kanBesluttes) return BesluttResultat.IkkeTilBeslutning(låstBehandling.status)
        if (beslutter in vurdertAv(con, låstBehandling.behandlingId)) return BesluttResultat.SammeSomVurderte
        return null
    }

    // Fire øyne: hvem som har gjort de aktive vurderingene. Kelvin teller ikke som person.
    private fun vurdertAv(con: Connection, behandlingId: UUID): Set<String> = setOfNotNull(
        RelevansRepository(con).hentAktiv(behandlingId)?.sporing?.vurdertAv,
        VilkarRepository(con).hentAktiv(behandlingId)?.sporing?.vurdertAv,
    ) - VurdertAv.KELVIN
}
