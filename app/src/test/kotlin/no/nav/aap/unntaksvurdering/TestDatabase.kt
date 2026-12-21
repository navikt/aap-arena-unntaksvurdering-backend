package no.nav.aap.unntaksvurdering

import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import javax.sql.DataSource

/** Én Postgres-container for alle testene, men egen database per test så de ikke påvirker hverandre. */
object TestDatabase {
    private val postgres by lazy { PostgreSQLContainer("postgres:17").apply { start() } }

    fun ny(): DataSource {
        val navn = "test_${UUID.randomUUID().toString().replace("-", "")}"
        postgres.createConnection("").use { con -> con.createStatement().use { it.execute("CREATE DATABASE $navn") } }
        return PGSimpleDataSource().apply {
            setURL(postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$navn"))
            user = postgres.username
            password = postgres.password
        }
    }
}

fun DataSource.tell(sql: String): Int = connection.use { con ->
    con.createStatement().use { stmt -> stmt.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }
}
