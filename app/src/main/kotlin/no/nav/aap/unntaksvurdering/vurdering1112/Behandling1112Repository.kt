package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.unntaksvurdering.Personident
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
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

    fun hentForVedtak(arenasaksnummer: Arenasaksnummer, arenaVedtakId: Long): Behandling1112? =
        connection.prepareStatement("$selectKolonner WHERE arenasaksnummer = ? AND arena_vedtak_id = ?").use { stmt ->
            stmt.setString(1, arenasaksnummer.verdi)
            stmt.setLong(2, arenaVedtakId)
            stmt.executeQuery().use { rs -> if (rs.next()) tilBehandling1112(rs) else null }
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

    fun opprett(
        arenasaksnummer: Arenasaksnummer,
        personident: Personident,
        tidspunkt: LocalDateTime,
        arenaVedtakId: Long? = null,
    ): UUID {
        val behandlingId = UUID.randomUUID()
        connection.prepareStatement(insert).use { stmt ->
            stmt.setObject(1, behandlingId)
            stmt.setString(2, arenasaksnummer.verdi)
            stmt.setString(3, personident.verdi)
            stmt.setString(4, Behandling1112Status.ÅPEN.name)
            stmt.setTimestamp(5, Timestamp.valueOf(tidspunkt))
            stmt.setObject(6, arenaVedtakId, Types.BIGINT)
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
        status = Behandling1112Status.valueOf(rs.getString("status")),
        opprettetTid = rs.getTimestamp("opprettet_tid").toLocalDateTime(),
        arenaVedtakId = rs.getLong("arena_vedtak_id").takeUnless { rs.wasNull() },
    )

    private companion object {
        @Language("PostgreSQL")
        val selectKolonner = """
            SELECT behandling_id, arenasaksnummer, personident, status, opprettet_tid, arena_vedtak_id
            FROM behandling_11_12
        """.trimIndent()

        @Language("PostgreSQL")
        val insert = """
            INSERT INTO behandling_11_12 (behandling_id, arenasaksnummer, personident, status, opprettet_tid, arena_vedtak_id)
            VALUES (?, ?, ?, ?, ?, ?)
        """.trimIndent()
    }
}
