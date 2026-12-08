package no.nav.aap.unntaksvurdering.vilkar

import no.nav.aap.unntaksvurdering.vurdering1112.Sporing
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Date
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Alternativene i nedtrekkslisten «Begrunnelse til brev». Frontend fyller ut et forslag til brevtekst ut fra valget.
 */
enum class BegrunnelseTilBrev {
    /** Er i arbeid og skal øke */
    ER_I_ARBEID_OG_SKAL_ØKE,

    /** Nær å skaffe arbeid */
    NÆR_Å_SKAFFE_ARBEID,

    /** Opplæringstiltak */
    OPPLÆRINGSTILTAK,

    /** Er ikke nær arbeid */
    ER_IKKE_NÆR_ARBEID,

    /** Annet */
    ANNET,
}

/**
 * Skjema 2: Vilkårsvurdering etter § 11-12. Om vilkåret er oppfylt, avgjør frontend ut fra svarene.
 */
data class VilkarVurdering(
    val vilkårsvurdering: String,
    val erIArbeid: Boolean,
    /** Bare besvart når brukeren er i arbeid. */
    val erNærVedÅØkeArbeidsevnen: Boolean?,
    /** Bare besvart når brukeren ikke er i arbeid. */
    val erNærVedÅKommeIArbeid: Boolean?,
    val deltarPåOpplæringstiltak: Boolean,
    val opplæringstiltakSluttdato: LocalDate?,
    val begrunnelseTilBrev: BegrunnelseTilBrev,
    val brevtekst: String,
    val sporing: Sporing,
)

/**
 * Samme grunnlag/vurdering-mønster som [no.nav.aap.unntaksvurdering.relevans.RelevansRepository].
 */
class VilkarRepository(private val connection: Connection) {

    fun hentAktiv(vurdering1112Id: Long): VilkarVurdering? =
        connection.prepareStatement(selectAktiv).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.executeQuery().use { rs -> if (rs.next()) tilVurdering(rs) else null }
        }

    /**
     * Ingen vilkårsvurdering er gjeldende etterpå. Vurderingsraden står urørt som historikk.
     */
    fun deaktiver(vurdering1112Id: Long) {
        connection.prepareStatement(deaktiverGrunnlag).use { stmt ->
            stmt.setLong(1, vurdering1112Id)
            stmt.executeUpdate()
        }
    }

    fun lagre(vurdering1112Id: Long, vurdering: VilkarVurdering) {
        deaktiver(vurdering1112Id)
        val vurderingId = connection.prepareStatement(insertVurdering, arrayOf("id")).use { stmt ->
            stmt.setString(1, vurdering.vilkårsvurdering)
            stmt.setBoolean(2, vurdering.erIArbeid)
            stmt.setBooleanOrNull(3, vurdering.erNærVedÅØkeArbeidsevnen)
            stmt.setBooleanOrNull(4, vurdering.erNærVedÅKommeIArbeid)
            stmt.setBoolean(5, vurdering.deltarPåOpplæringstiltak)
            val sluttdato = vurdering.opplæringstiltakSluttdato
            if (sluttdato == null) stmt.setNull(6, Types.DATE) else stmt.setDate(6, Date.valueOf(sluttdato))
            stmt.setString(7, vurdering.begrunnelseTilBrev.name)
            stmt.setString(8, vurdering.brevtekst)
            stmt.setString(9, vurdering.sporing.vurdertAv)
            stmt.setTimestamp(10, Timestamp.valueOf(vurdering.sporing.opprettetTid))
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

    private fun tilVurdering(rs: ResultSet) = VilkarVurdering(
        vilkårsvurdering = rs.getString("vilkarsvurdering"),
        erIArbeid = rs.getBoolean("er_i_arbeid"),
        erNærVedÅØkeArbeidsevnen = rs.getBooleanOrNull("er_naer_ved_a_oke_arbeidsevne"),
        erNærVedÅKommeIArbeid = rs.getBooleanOrNull("er_naer_ved_a_komme_i_arbeid"),
        deltarPåOpplæringstiltak = rs.getBoolean("deltar_pa_opplaeringstiltak"),
        opplæringstiltakSluttdato = rs.getDate("opplaeringstiltak_sluttdato")?.toLocalDate(),
        begrunnelseTilBrev = BegrunnelseTilBrev.valueOf(rs.getString("begrunnelse_til_brev")),
        brevtekst = rs.getString("brevtekst"),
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
            SELECT v.vilkarsvurdering, v.er_i_arbeid, v.er_naer_ved_a_oke_arbeidsevne, v.er_naer_ved_a_komme_i_arbeid,
                   v.deltar_pa_opplaeringstiltak, v.opplaeringstiltak_sluttdato, v.begrunnelse_til_brev, v.brevtekst,
                   v.vurdert_av, v.opprettet_tid, v.besluttet_av, v.besluttet_tid
            FROM vilkar_grunnlag g
            JOIN vilkar_vurdering v ON v.id = g.vilkar_vurdering_id
            WHERE g.vurdering_11_12_id = ? AND g.aktiv
        """.trimIndent()

        @Language("PostgreSQL")
        val deaktiverGrunnlag = "UPDATE vilkar_grunnlag SET aktiv = FALSE WHERE vurdering_11_12_id = ? AND aktiv"

        @Language("PostgreSQL")
        val insertVurdering = """
            INSERT INTO vilkar_vurdering (vilkarsvurdering, er_i_arbeid, er_naer_ved_a_oke_arbeidsevne,
                er_naer_ved_a_komme_i_arbeid, deltar_pa_opplaeringstiltak, opplaeringstiltak_sluttdato,
                begrunnelse_til_brev, brevtekst, vurdert_av, opprettet_tid)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        @Language("PostgreSQL")
        val insertGrunnlag = """
            INSERT INTO vilkar_grunnlag (vurdering_11_12_id, vilkar_vurdering_id, aktiv, opprettet_tid)
            VALUES (?, ?, TRUE, ?)
        """.trimIndent()

        // Eneste tillatte endring av en vurderingsrad: beslutningsfeltene settes én gang
        @Language("PostgreSQL")
        val beslutt = """
            UPDATE vilkar_vurdering SET besluttet_av = ?, besluttet_tid = ?
            WHERE besluttet_av IS NULL AND id IN (
                SELECT vilkar_vurdering_id FROM vilkar_grunnlag WHERE vurdering_11_12_id = ? AND aktiv
            )
        """.trimIndent()
    }
}

private fun PreparedStatement.setBooleanOrNull(index: Int, verdi: Boolean?) {
    if (verdi == null) setNull(index, Types.BOOLEAN) else setBoolean(index, verdi)
}

// getBoolean gir false for NULL; vi må skille «ikke besvart» fra «nei»
private fun ResultSet.getBooleanOrNull(kolonne: String): Boolean? {
    val verdi = getBoolean(kolonne)
    return if (wasNull()) null else verdi
}
