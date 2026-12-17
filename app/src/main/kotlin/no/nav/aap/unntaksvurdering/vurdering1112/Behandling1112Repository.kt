package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.unntaksvurdering.Personident
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID

class Behandling1112Repository(private val connection: Connection) {

    fun hent(behandlingId: UUID): Behandling1112? =
        connection.prepareStatement("$selectKolonner WHERE behandling_id = ?").use { stmt ->
            stmt.setObject(1, behandlingId)
            stmt.executeQuery().use { rs -> if (rs.next()) tilBehandling1112(rs) else null }
        }

    /** Alle behandlinger på saken, eldste først. */
    fun hentAlle(arenasaksnummer: Arenasaksnummer): List<Behandling1112> =
        connection.prepareStatement("$selectKolonner WHERE arenasaksnummer = ? ORDER BY opprettet_tid").use { stmt ->
            stmt.setString(1, arenasaksnummer.verdi)
            stmt.executeQuery().use { rs -> generateSequence { if (rs.next()) tilBehandling1112(rs) else null }.toList() }
        }

    /**
     * Låser behandlingsraden til transaksjonen er ferdig. Brukes før tilstanden sjekkes og endres, så to samtidige
     * kall (f.eks. beslutt og ny vurdering) ikke begge går gjennom sjekken.
     */
    fun hentOgLåsForOppdatering(behandlingId: UUID): Behandling1112 =
        connection.prepareStatement("$selectKolonner WHERE behandling_id = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, behandlingId)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Fant ikke behandling med behandlingId $behandlingId" }
                tilBehandling1112(rs)
            }
        }

    fun opprett(arenasaksnummer: Arenasaksnummer, personident: Personident, arenaSakId: String, tidspunkt: LocalDateTime): UUID {
        val behandlingId = UUID.randomUUID()
        connection.prepareStatement(insert).use { stmt ->
            stmt.setObject(1, behandlingId)
            stmt.setString(2, arenasaksnummer.verdi)
            stmt.setString(3, personident.verdi)
            stmt.setString(4, arenaSakId)
            stmt.setString(5, Behandling1112Status.ÅPEN.name)
            stmt.setTimestamp(6, Timestamp.valueOf(tidspunkt))
            stmt.executeUpdate()
        }
        return behandlingId
    }

    fun oppdaterStatus(behandlingId: UUID, status: Behandling1112Status) {
        connection.prepareStatement("UPDATE behandling_11_12 SET status = ? WHERE behandling_id = ?").use { stmt ->
            stmt.setString(1, status.name)
            stmt.setObject(2, behandlingId)
            stmt.executeUpdate()
        }
    }

    private fun tilBehandling1112(rs: ResultSet) = Behandling1112(
        behandlingId = rs.getObject("behandling_id", UUID::class.java),
        arenasaksnummer = requireNotNull(Arenasaksnummer.fraString(rs.getString("arenasaksnummer"))),
        personident = requireNotNull(Personident.fraString(rs.getString("personident"))),
        arenaSakId = rs.getString("arena_sak_id"),
        status = Behandling1112Status.valueOf(rs.getString("status")),
        opprettetTid = rs.getTimestamp("opprettet_tid").toLocalDateTime(),
    )

    private companion object {
        @Language("PostgreSQL")
        val selectKolonner =
            "SELECT behandling_id, arenasaksnummer, personident, arena_sak_id, status, opprettet_tid FROM behandling_11_12"

        @Language("PostgreSQL")
        val insert = """
            INSERT INTO behandling_11_12 (behandling_id, arenasaksnummer, personident, arena_sak_id, status, opprettet_tid)
            VALUES (?, ?, ?, ?, ?, ?)
        """.trimIndent()
    }
}
