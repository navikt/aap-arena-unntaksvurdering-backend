package no.nav.aap.unntaksvurdering.vurdering1112

import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDateTime

enum class Beslutningsutfall {
    GODKJENT,
    SENDT_TILBAKE,
}

data class Beslutning(
    val utfall: Beslutningsutfall,
    val kommentar: String?,
    val besluttetAv: String,
    val tidspunkt: LocalDateTime,
)

class BeslutningRepository(private val connection: Connection) {

    fun lagre(vurdering1112Id: Long, beslutning: Beslutning) {
        connection.prepareStatement(insert).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.setString(2, beslutning.utfall.name)
            if (beslutning.kommentar == null) stmt.setNull(3, Types.VARCHAR) else stmt.setString(3, beslutning.kommentar)
            stmt.setString(4, beslutning.besluttetAv)
            stmt.setTimestamp(5, Timestamp.valueOf(beslutning.tidspunkt))
            stmt.executeUpdate()
        }
    }

    fun hentSiste(vurdering1112Id: Long): Beslutning? =
        connection.prepareStatement(selectSiste).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                Beslutning(
                    utfall = Beslutningsutfall.valueOf(rs.getString("utfall")),
                    kommentar = rs.getString("kommentar"),
                    besluttetAv = rs.getString("besluttet_av"),
                    tidspunkt = rs.getTimestamp("opprettet_tid").toLocalDateTime(),
                )
            }
        }

    private companion object {
        @Language("PostgreSQL")
        val insert = """
            INSERT INTO beslutning (vurdering_11_12_id, utfall, kommentar, besluttet_av, opprettet_tid)
            VALUES (?, ?, ?, ?, ?)
        """.trimIndent()

        @Language("PostgreSQL")
        val selectSiste = """
            SELECT utfall, kommentar, besluttet_av, opprettet_tid FROM beslutning
            WHERE vurdering_11_12_id = ? ORDER BY opprettet_tid DESC, id DESC LIMIT 1
        """.trimIndent()
    }
}
