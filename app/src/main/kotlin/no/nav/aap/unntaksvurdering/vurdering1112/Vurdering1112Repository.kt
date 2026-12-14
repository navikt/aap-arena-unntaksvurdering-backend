package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.unntaksvurdering.Personident
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID

class Vurdering1112Repository(private val connection: Connection) {

    fun hent(behandlingId: UUID): Vurdering1112? =
        connection.prepareStatement("$selectKolonner WHERE behandling_id = ?").use { stmt ->
            stmt.setObject(1, behandlingId)
            stmt.executeQuery().use { rs -> if (rs.next()) tilVurdering1112(rs) else null }
        }

    /** Alle behandlinger på saken, eldste først. */
    fun hentAlle(arenasaksnummer: Arenasaksnummer): List<Vurdering1112> =
        connection.prepareStatement("$selectKolonner WHERE arenasaksnummer = ? ORDER BY opprettet_tid, id").use { stmt ->
            stmt.setString(1, arenasaksnummer.verdi)
            stmt.executeQuery().use { rs -> generateSequence { if (rs.next()) tilVurdering1112(rs) else null }.toList() }
        }

    /**
     * Låser raden til transaksjonen er ferdig. Brukes før tilstanden sjekkes og endres, så to samtidige kall
     * (f.eks. beslutt og ny vurdering) ikke begge går gjennom sjekken.
     */
    fun hentOgLås(id: Long): Vurdering1112 =
        connection.prepareStatement("$selectKolonner WHERE id = ? FOR UPDATE").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Fant ikke 11-12-vurdering med id $id" }
                tilVurdering1112(rs)
            }
        }

    fun opprett(arenasaksnummer: Arenasaksnummer, personident: Personident, arenaSakId: String, tidspunkt: LocalDateTime): UUID {
        val behandlingId = UUID.randomUUID()
        connection.prepareStatement(insert).use { stmt ->
            stmt.setObject(1, behandlingId)
            stmt.setString(2, arenasaksnummer.verdi)
            stmt.setString(3, personident.verdi)
            stmt.setString(4, arenaSakId)
            stmt.setString(5, Vurdering1112Status.ÅPEN.name)
            stmt.setTimestamp(6, Timestamp.valueOf(tidspunkt))
            stmt.executeUpdate()
        }
        return behandlingId
    }

    fun oppdaterStatus(id: Long, status: Vurdering1112Status) {
        connection.prepareStatement("UPDATE vurdering_11_12 SET status = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, status.name)
            stmt.setLong(2, id)
            stmt.executeUpdate()
        }
    }

    private fun tilVurdering1112(rs: ResultSet) = Vurdering1112(
        id = rs.getLong("id"),
        behandlingId = rs.getObject("behandling_id", UUID::class.java),
        arenasaksnummer = requireNotNull(Arenasaksnummer.fraString(rs.getString("arenasaksnummer"))),
        personident = requireNotNull(Personident.fraString(rs.getString("personident"))),
        arenaSakId = rs.getString("arena_sak_id"),
        status = Vurdering1112Status.valueOf(rs.getString("status")),
        opprettetTid = rs.getTimestamp("opprettet_tid").toLocalDateTime(),
    )

    private companion object {
        @Language("PostgreSQL")
        val selectKolonner =
            "SELECT id, behandling_id, arenasaksnummer, personident, arena_sak_id, status, opprettet_tid FROM vurdering_11_12"

        @Language("PostgreSQL")
        val insert = """
            INSERT INTO vurdering_11_12 (behandling_id, arenasaksnummer, personident, arena_sak_id, status, opprettet_tid)
            VALUES (?, ?, ?, ?, ?, ?)
        """.trimIndent()
    }
}
