package no.nav.aap.unntaksvurdering.relevans

import no.nav.aap.unntaksvurdering.vurdering1112.Sporing
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDateTime

/**
 * Skjema 1: Er det aktuelt å vurdere brukeren for unntak etter § 11-12.
 */
enum class Relevans1112 {
    /** Ja */
    JA,

    /** Nei, brukeren er tilbake i arbeid og skal avslutte AAP før det er behov for unntak */
    NEI_TILBAKE_I_ARBEID,

    /** Nei, brukeren vurderes for uføre og skal over på § 11-18 */
    NEI_VURDERES_FOR_UFØRE,

    /** Nei, brukeren er avklart til arbeid og skal over på § 11-17 */
    NEI_AVKLART_TIL_ARBEID;

    /** Bare ved [JA] skal vilkårene i 11-12 vurderes (skjema 2). */
    val erRelevant: Boolean get() = this == JA
}

data class RelevansVurdering(
    val relevans: Relevans1112,
    val begrunnelse: String?,
    val sporing: Sporing,
)

/**
 * Grunnlaget peker på gjeldende vurdering. Ny vurdering: forrige grunnlag settes inaktivt, og ny vurdering og
 * nytt aktivt grunnlag settes inn. Vurderingsrader slettes eller endres aldri, bortsett fra at
 * beslutningsfeltene settes én gang.
 */
class RelevansRepository(private val connection: Connection) {

    fun hentAktiv(vurdering1112Id: Long): RelevansVurdering? =
        connection.prepareStatement(selectAktiv).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.executeQuery().use { rs -> if (rs.next()) tilVurdering(rs) else null }
        }

    fun lagre(vurdering1112Id: Long, vurdering: RelevansVurdering) {
        connection.prepareStatement(deaktiverGrunnlag).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.executeUpdate()
        }
        val vurderingId = connection.prepareStatement(insertVurdering, arrayOf("id")).use { stmt ->
            stmt.setString(1, vurdering.relevans.name)
            if (vurdering.begrunnelse == null) stmt.setNull(2, Types.VARCHAR) else stmt.setString(2, vurdering.begrunnelse)
            stmt.setString(3, vurdering.sporing.vurdertAv)
            stmt.setTimestamp(4, Timestamp.valueOf(vurdering.sporing.opprettetTid))
            stmt.executeUpdate()
            stmt.generatedKeys.use { keys -> check(keys.next()); keys.getLong(1) }
        }
        connection.prepareStatement(insertGrunnlag).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.setLong(2, vurderingId)
            stmt.setTimestamp(3, Timestamp.valueOf(vurdering.sporing.opprettetTid))
            stmt.executeUpdate()
        }
    }

    fun beslutt(vurdering1112Id: Long, besluttetAv: String, tidspunkt: LocalDateTime) {
        connection.prepareStatement(beslutt).use { stmt ->
            stmt.setString(1, besluttetAv)
            stmt.setTimestamp(2, Timestamp.valueOf(tidspunkt))
            stmt.setLong(3, vurdering1112Id)
            stmt.executeUpdate()
        }
    }

    private fun tilVurdering(rs: ResultSet) = RelevansVurdering(
        relevans = Relevans1112.valueOf(rs.getString("relevans")),
        begrunnelse = rs.getString("begrunnelse"),
        sporing = Sporing(
            vurdertAv = rs.getString("vurdert_av"),
            opprettetTid = rs.getTimestamp("opprettet_tid").toLocalDateTime(),
            besluttetAv = rs.getString("besluttet_av"),
            besluttetTid = rs.getTimestamp("besluttet_tid")?.toLocalDateTime(),
        ),
    )

    private companion object {
        @Language("PostgreSQL")
        val selectAktiv = """
            SELECT v.relevans, v.begrunnelse, v.vurdert_av, v.opprettet_tid, v.besluttet_av, v.besluttet_tid
            FROM relevans_grunnlag g
            JOIN relevans_vurdering v ON v.id = g.relevans_vurdering_id
            WHERE g.vurdering_11_12_id = ? AND g.aktiv
        """.trimIndent()

        @Language("PostgreSQL")
        val deaktiverGrunnlag = "UPDATE relevans_grunnlag SET aktiv = FALSE WHERE vurdering_11_12_id = ? AND aktiv"

        @Language("PostgreSQL")
        val insertVurdering = """
            INSERT INTO relevans_vurdering (relevans, begrunnelse, vurdert_av, opprettet_tid) VALUES (?, ?, ?, ?)
        """.trimIndent()

        @Language("PostgreSQL")
        val insertGrunnlag = """
            INSERT INTO relevans_grunnlag (vurdering_11_12_id, relevans_vurdering_id, aktiv, opprettet_tid)
            VALUES (?, ?, TRUE, ?)
        """.trimIndent()

        // Eneste tillatte endring av en vurderingsrad: beslutningsfeltene settes én gang
        @Language("PostgreSQL")
        val beslutt = """
            UPDATE relevans_vurdering SET besluttet_av = ?, besluttet_tid = ?
            WHERE besluttet_av IS NULL AND id IN (
                SELECT relevans_vurdering_id FROM relevans_grunnlag WHERE vurdering_11_12_id = ? AND aktiv
            )
        """.trimIndent()
    }
}
