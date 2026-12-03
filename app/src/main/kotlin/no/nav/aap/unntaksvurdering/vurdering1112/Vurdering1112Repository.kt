package no.nav.aap.unntaksvurdering.vurdering1112

import no.nav.aap.unntaksvurdering.Personident
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.LocalDateTime

class Vurdering1112Repository(private val connection: Connection) {

    fun hent(arenasaksnummer: Arenasaksnummer): Vurdering1112? =
        connection.prepareStatement(select).use { stmt ->
            stmt.setString(1, arenasaksnummer.verdi)
            stmt.executeQuery().use { rs -> if (rs.next()) tilVurdering1112(rs) else null }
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

    fun opprett(arenasaksnummer: Arenasaksnummer, personident: Personident, tidspunkt: LocalDateTime): Long =
        connection.prepareStatement(insert, arrayOf("id")).use { stmt ->
            stmt.setString(1, arenasaksnummer.verdi)
            stmt.setString(2, personident.verdi)
            stmt.setString(3, Vurdering1112Status.ÅPEN.name)
            stmt.setTimestamp(4, Timestamp.valueOf(tidspunkt))
            stmt.executeUpdate()
            stmt.generatedKeys.use { keys ->
                check(keys.next()) { "Fikk ikke generert id for 11-12-vurdering" }
                keys.getLong(1)
            }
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
        arenasaksnummer = requireNotNull(Arenasaksnummer.fraString(rs.getString("arenasaksnummer"))),
        personident = requireNotNull(Personident.fraString(rs.getString("personident"))),
        status = Vurdering1112Status.valueOf(rs.getString("status")),
        opprettetTid = rs.getTimestamp("opprettet_tid").toLocalDateTime(),
    )

    private companion object {
        @Language("PostgreSQL")
        val selectKolonner = "SELECT id, arenasaksnummer, personident, status, opprettet_tid FROM vurdering_11_12"

        @Language("PostgreSQL")
        val select = "$selectKolonner WHERE arenasaksnummer = ?"

        @Language("PostgreSQL")
        val insert = """
            INSERT INTO vurdering_11_12 (arenasaksnummer, personident, status, opprettet_tid) VALUES (?, ?, ?, ?)
        """.trimIndent()
    }
}
