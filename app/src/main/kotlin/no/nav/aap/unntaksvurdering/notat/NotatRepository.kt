package no.nav.aap.unntaksvurdering.notat

import no.nav.aap.unntaksvurdering.Personident
import no.nav.aap.unntaksvurdering.database.map
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.Timestamp
import java.time.LocalDateTime

data class Notat(
    val id: Long,
    val tekst: String,
    val opprettetAv: String,
    val opprettetTid: LocalDateTime,
)

class NotatRepository(private val connection: Connection) {

    fun lagre(personident: Personident, tekst: String, opprettetAv: String): Long {
        connection.prepareStatement(insertNotat, arrayOf("id")).use { stmt ->
            stmt.setString(1, personident.verdi)
            stmt.setString(2, tekst)
            stmt.setString(3, opprettetAv)
            stmt.setTimestamp(4, Timestamp.valueOf(LocalDateTime.now()))
            stmt.executeUpdate()
            stmt.generatedKeys.use { keys ->
                check(keys.next()) { "Fikk ikke generert id for notat" }
                return keys.getLong(1)
            }
        }
    }

    fun hent(identer: List<Personident>): List<Notat> {
        require(identer.isNotEmpty()) { "Må ha minst én ident" }
        connection.prepareStatement(selectNotater).use { stmt ->
            stmt.setArray(1, connection.createArrayOf("VARCHAR", identer.map { it.verdi }.toTypedArray()))
            stmt.executeQuery().use { rs ->
                return rs.map { row ->
                    Notat(
                        id = row.getLong("id"),
                        tekst = row.getString("tekst"),
                        opprettetAv = row.getString("opprettet_av"),
                        opprettetTid = row.getTimestamp("opprettet_tid").toLocalDateTime(),
                    )
                }
            }
        }
    }

    private companion object {
        @Language("PostgreSQL")
        val insertNotat = """
            INSERT INTO notat (personident, tekst, opprettet_av, opprettet_tid) VALUES (?, ?, ?, ?)
        """.trimIndent()

        @Language("PostgreSQL")
        val selectNotater = """
            SELECT id, tekst, opprettet_av, opprettet_tid FROM notat WHERE personident = ANY (?) ORDER BY opprettet_tid, id
        """.trimIndent()
    }
}
