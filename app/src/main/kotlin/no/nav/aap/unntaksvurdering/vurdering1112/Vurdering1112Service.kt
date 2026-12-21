package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.tilgang.Rolle
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGateway
import no.nav.aap.unntaksvurdering.oppgave.Vurdering1112OppdatertHendelse
import no.nav.aap.unntaksvurdering.oppgave.Vurdering1112Retur
import no.nav.aap.unntaksvurdering.oppgave.tilOppgavestatus
import no.nav.aap.unntaksvurdering.relevans.Relevans1112
import no.nav.aap.unntaksvurdering.relevans.RelevansRepository
import no.nav.aap.unntaksvurdering.relevans.RelevansVurdering
import no.nav.aap.unntaksvurdering.vilkar.VilkarRepository
import no.nav.aap.unntaksvurdering.vilkar.VilkarVurdering
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDateTime
import java.util.UUID

sealed interface OpprettResultat {
    data class Opprettet(val behandling: Behandling1112) : OpprettResultat
    data class ÅpenBehandlingFinnes(val behandling: Behandling1112) : OpprettResultat

    /** Saken har hatt en behandling for samme vedtak i Arena, uansett status. */
    data class VedtaketErBehandlet(val behandling: Behandling1112) : OpprettResultat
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
}

/**
 * Hva innlogget bruker kan gjøre på behandlingen nå. Regnes ut her, så frontend ikke trenger å kjenne reglene.
 */
data class Handlinger(val kanVurdere: Boolean, val kanBeslutte: Boolean)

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
    private val oppgaveGateway: OppgaveGateway,
) {
    suspend fun hent(behandlingId: UUID): Behandling1112? =
        database.transaksjon { con -> Behandling1112Repository(con).hent(behandlingId) }

    suspend fun hentAlle(arenasaksnummer: Arenasaksnummer): List<Behandling1112> =
        database.transaksjon { con -> Behandling1112Repository(con).hentAlle(arenasaksnummer) }

    /**
     * Oppretter ny behandling når [sjekkKanOpprette] godtar det.
     * Ny behandling får automatisk relevansvurdering [Relevans1112.JA] fra [VurdertAv.KELVIN].
     *
     * @param arenaVedtakId gjeldende vedtak i Arena, satt av den nattlige jobben. Saken får bare én behandling per
     * vedtak, også når den forrige er avsluttet. Triggeren kjenner ikke vedtaket og sender `null`.
     */
    suspend fun opprett(arenasaksnummer: Arenasaksnummer, arenaVedtakId: Long? = null): OpprettResultat {
        sjekkKanOpprette(arenasaksnummer, arenaVedtakId)?.let { return it }

        // Hentes før transaksjonen, så vi ikke holder en connection mens vi venter på arenaoppslag
        val personident = arenaoppslagGateway.hentPersonidentForSak(arenasaksnummer)
            ?: return OpprettResultat.SakFinnesIkkeIArena

        return try {
            val behandlingId = database.transaksjon { con ->
                val nå = LocalDateTime.now()
                val repository = Behandling1112Repository(con)
                val behandlingId = repository.opprett(arenasaksnummer, personident, nå, arenaVedtakId)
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
            requireNotNull(sjekkKanOpprette(arenasaksnummer, arenaVedtakId))
        }
    }

    /**
     * Avslag når saken ikke kan få en ny behandling, ellers `null`. Nye vilkår for opprettelse (f.eks. tilstanden
     * til saken i Arena) legges til her.
     */
    private suspend fun sjekkKanOpprette(arenasaksnummer: Arenasaksnummer, arenaVedtakId: Long?): OpprettResultat? =
        database.transaksjon { con ->
            val repository = Behandling1112Repository(con)
            repository.hentAlle(arenasaksnummer).firstOrNull { !it.status.erAvsluttet }
                ?.let { return@transaksjon OpprettResultat.ÅpenBehandlingFinnes(it) }
            // Kandidaten står i lista fra arenaoppslag til Arena har vedtak for neste periode. Uten denne sjekken
            // ville saken fått en ny behandling hver natt etter at den forrige ble besluttet eller avsluttet.
            arenaVedtakId?.let { repository.hentForVedtak(arenasaksnummer, it) }
                ?.let { return@transaksjon OpprettResultat.VedtaketErBehandlet(it) }
            null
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
     */
    suspend fun godkjenn(behandling: Behandling1112, beslutter: String): BesluttResultat =
        database.transaksjon { con ->
            sjekkKanBeslutte(con, behandling.behandlingId, beslutter)?.let { return@transaksjon it }

            val nå = LocalDateTime.now()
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

    /**
     * Beslutter sender tilbake til veileder med kommentar. Vurderingene blir ikke besluttet, og veileder må lagre
     * ny vilkårsvurdering før behandlingen kan besluttes igjen.
     */
    suspend fun sendTilbake(behandling: Behandling1112, beslutter: String, kommentar: String): BesluttResultat =
        database.transaksjon { con ->
            sjekkKanBeslutte(con, behandling.behandlingId, beslutter)?.let { return@transaksjon it }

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
     * Låser behandlingen og returnerer et avslag, eller `null` hvis beslutter kan gå videre.
     */
    private fun sjekkKanBeslutte(con: Connection, behandlingId: UUID, beslutter: String): BesluttResultat? {
        val låstBehandling = Behandling1112Repository(con).hentOgLåsForOppdatering(behandlingId)
        if (!låstBehandling.status.kanBesluttes) return BesluttResultat.IkkeTilBeslutning(låstBehandling.status)
        if (beslutter in vurdertAv(con, behandlingId)) return BesluttResultat.SammeSomVurderte
        return null
    }

    // Fire øyne: hvem som har gjort de aktive vurderingene. Kelvin teller ikke som person.
    private fun vurdertAv(con: Connection, behandlingId: UUID): Set<String> = setOfNotNull(
        RelevansRepository(con).hentAktiv(behandlingId)?.sporing?.vurdertAv,
        VilkarRepository(con).hentAktiv(behandlingId)?.sporing?.vurdertAv,
    ) - VurdertAv.KELVIN
}
