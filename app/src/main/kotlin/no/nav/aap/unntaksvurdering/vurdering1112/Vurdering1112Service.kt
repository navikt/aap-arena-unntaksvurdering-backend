package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.tilgang.Rolle
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.database.Database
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
    data class Opprettet(val vurdering1112: Vurdering1112) : OpprettResultat
    data class ÅpenBehandlingFinnes(val vurdering1112: Vurdering1112) : OpprettResultat
    data object SakFinnesIkkeIArena : OpprettResultat
}

sealed interface LagreResultat {
    data object Lagret : LagreResultat
    data class IkkeRedigerbar(val status: Vurdering1112Status) : LagreResultat
    data class VilkårIkkeRelevant(val status: Vurdering1112Status) : LagreResultat
}

sealed interface BesluttResultat {
    data object Utført : BesluttResultat
    data class IkkeTilBeslutning(val status: Vurdering1112Status) : BesluttResultat
    data object SammeSomVurderte : BesluttResultat
}

/**
 * Hva innlogget bruker kan gjøre på saken nå. Regnes ut her, så frontend ikke trenger å kjenne reglene.
 */
data class Handlinger(val kanVurdere: Boolean, val kanBeslutte: Boolean)

// SQLState i Postgres for brudd på unik-constraint
private const val UNIK_CONSTRAINT_BRUDD = "23505"

class Vurdering1112Service(
    private val database: Database,
    private val arenaoppslagGateway: ArenaoppslagGateway,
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
        val personident = arenaoppslagGateway.hentPersonidentForSak(arenasaksnummer)
            ?: return OpprettResultat.SakFinnesIkkeIArena

        return try {
            val behandlingId = database.transaksjon { con ->
                val nå = LocalDateTime.now()
                val repository = Vurdering1112Repository(con)
                val behandlingId = repository.opprett(arenasaksnummer, personident, nå)
                RelevansRepository(con).lagre(
                    requireNotNull(repository.hent(behandlingId)).id,
                    RelevansVurdering(Relevans1112.JA, begrunnelse = null, Sporing(VurdertAv.KELVIN, nå)),
                )
                behandlingId
            }
            OpprettResultat.Opprettet(requireNotNull(hent(behandlingId)))
        } catch (e: SQLException) {
            // To samtidige kall for samme sak: databasen stopper det ene, og vi svarer med den som ble laget
            if (e.sqlState != UNIK_CONSTRAINT_BRUDD) throw e
            requireNotNull(sjekkKanOpprette(arenasaksnummer))
        }
    }

    /**
     * Avslag når saken ikke kan få en ny behandling, ellers `null`. Nye vilkår for opprettelse (f.eks. tilstanden
     * til saken i Arena) legges til her.
     */
    private suspend fun sjekkKanOpprette(arenasaksnummer: Arenasaksnummer): OpprettResultat? {
        hentAlle(arenasaksnummer).firstOrNull { it.status != Vurdering1112Status.BESLUTTET }
            ?.let { return OpprettResultat.ÅpenBehandlingFinnes(it) }
        return null
    }

    suspend fun hentRelevans(vurdering1112: Vurdering1112): RelevansVurdering? =
        database.transaksjon { con -> RelevansRepository(con).hentAktiv(vurdering1112.id) }

    suspend fun hentVilkår(vurdering1112: Vurdering1112): VilkarVurdering? =
        database.transaksjon { con -> VilkarRepository(con).hentAktiv(vurdering1112.id) }

    /**
     * Siste tilbakesending fra beslutter, når saken er sendt tilbake. Ellers `null`.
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
     * Er 11-12 ikke relevant, skal vilkårene ikke vurderes: en tidligere vilkårsvurdering gjøres inaktiv, så den
     * ikke besluttes eller teller i fire øyne, og saken går rett til beslutter.
     */
    suspend fun lagreRelevans(vurdering1112: Vurdering1112, vurdering: RelevansVurdering): LagreResultat =
        database.transaksjon { con ->
            val repository = Vurdering1112Repository(con)
            val låst = repository.hentOgLås(vurdering1112.id)
            if (!låst.status.kanVurderes) return@transaksjon LagreResultat.IkkeRedigerbar(låst.status)

            RelevansRepository(con).lagre(låst.id, vurdering)
            if (!vurdering.relevans.erRelevant) {
                VilkarRepository(con).deaktiver(låst.id)
                repository.oppdaterStatus(låst.id, Vurdering1112Status.TIL_BESLUTNING)
            }
            LagreResultat.Lagret
        }

    /**
     * Lagring av vilkårsvurderingen sender saken til beslutter, også etter en tilbakesending. Krever at gjeldende
     * relevans er `JA`.
     */
    suspend fun lagreVilkår(vurdering1112: Vurdering1112, vurdering: VilkarVurdering): LagreResultat =
        database.transaksjon { con ->
            val repository = Vurdering1112Repository(con)
            val låst = repository.hentOgLås(vurdering1112.id)
            if (!låst.status.kanVurderes) return@transaksjon LagreResultat.IkkeRedigerbar(låst.status)

            if (RelevansRepository(con).hentAktiv(låst.id)?.relevans?.erRelevant != true) {
                return@transaksjon LagreResultat.VilkårIkkeRelevant(låst.status)
            }

            VilkarRepository(con).lagre(låst.id, vurdering)
            repository.oppdaterStatus(låst.id, Vurdering1112Status.TIL_BESLUTNING)
            LagreResultat.Lagret
        }

    /**
     * Beslutter godkjenner de aktive vurderingene. Rollen sjekkes i ruten; her sjekkes tilstand og fire øyne.
     */
    suspend fun godkjenn(vurdering1112: Vurdering1112, beslutter: String): BesluttResultat =
        database.transaksjon { con ->
            sjekkKanBeslutte(con, vurdering1112.id, beslutter)?.let { return@transaksjon it }

            val nå = LocalDateTime.now()
            RelevansRepository(con).beslutt(vurdering1112.id, beslutter, nå)
            VilkarRepository(con).beslutt(vurdering1112.id, beslutter, nå)
            BeslutningRepository(con).lagre(
                vurdering1112.id,
                Beslutning(Beslutningsutfall.GODKJENT, kommentar = null, besluttetAv = beslutter, tidspunkt = nå),
            )
            Vurdering1112Repository(con).oppdaterStatus(vurdering1112.id, Vurdering1112Status.BESLUTTET)
            BesluttResultat.Utført
        }

    /**
     * Beslutter sender tilbake til veileder med kommentar. Vurderingene blir ikke besluttet, og veileder må lagre
     * ny vilkårsvurdering før saken kan besluttes igjen.
     */
    suspend fun sendTilbake(vurdering1112: Vurdering1112, beslutter: String, kommentar: String): BesluttResultat =
        database.transaksjon { con ->
            sjekkKanBeslutte(con, vurdering1112.id, beslutter)?.let { return@transaksjon it }

            BeslutningRepository(con).lagre(
                vurdering1112.id,
                Beslutning(Beslutningsutfall.SENDT_TILBAKE, kommentar, beslutter, LocalDateTime.now()),
            )
            Vurdering1112Repository(con).oppdaterStatus(vurdering1112.id, Vurdering1112Status.SENDT_TILBAKE)
            BesluttResultat.Utført
        }

    /**
     * Låser saken og returnerer et avslag, eller `null` hvis beslutter kan gå videre.
     */
    private fun sjekkKanBeslutte(con: Connection, vurdering1112Id: Long, beslutter: String): BesluttResultat? {
        val låst = Vurdering1112Repository(con).hentOgLås(vurdering1112Id)
        if (!låst.status.kanBesluttes) return BesluttResultat.IkkeTilBeslutning(låst.status)
        if (beslutter in vurdertAv(con, vurdering1112Id)) return BesluttResultat.SammeSomVurderte
        return null
    }

    // Fire øyne: hvem som har gjort de aktive vurderingene. Kelvin teller ikke som person.
    private fun vurdertAv(con: Connection, vurdering1112Id: Long): Set<String> = setOfNotNull(
        RelevansRepository(con).hentAktiv(vurdering1112Id)?.sporing?.vurdertAv,
        VilkarRepository(con).hentAktiv(vurdering1112Id)?.sporing?.vurdertAv,
    ) - VurdertAv.KELVIN
}
