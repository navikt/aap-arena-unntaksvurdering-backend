package no.nav.aap.unntaksvurdering.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nav.aap.unntaksvurdering.DbConfig
import no.nav.aap.unntaksvurdering.Metrics
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MAKS_POOLSTØRRELSE = 10

class Database(private val dataSource: DataSource) {
    // Blokkerende JDBC-kall må ut av Netty sine event loop-tråder. Begrenset til poolstørrelsen,
    // fordi flere samtidige kall uansett bare venter på en ledig connection.
    private val dbDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(
        (dataSource as? HikariDataSource)?.maximumPoolSize ?: MAKS_POOLSTØRRELSE
    )

    /**
     * Kjører [block] i én transaksjon. Committer når blokken fullfører, ruller tilbake ved exception.
     */
    suspend fun <T> transaksjon(block: suspend (Connection) -> T): T = withContext(dbDispatcher) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                block(connection).also { connection.commit() }
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            }
        }
    }

    companion object {
        fun opprettDataSource(config: DbConfig): HikariDataSource = HikariDataSource(HikariConfig().apply {
            jdbcUrl = config.jdbcUrl
            maximumPoolSize = MAKS_POOLSTØRRELSE
            connectionTimeout = 5.seconds.inWholeMilliseconds
            maxLifetime = 30.minutes.inWholeMilliseconds
            initializationFailTimeout = 15.seconds.inWholeMilliseconds
            metricRegistry = Metrics.prometheus
        })

        fun migrer(dataSource: DataSource) {
            Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .validateMigrationNaming(true)
                .load()
                .migrate()
        }
    }
}

fun <T : Any> ResultSet.map(block: (ResultSet) -> T): List<T> = sequence {
    while (next()) yield(block(this@map))
}.toList()
