package no.nav.aap.unntaksvurdering

import no.nav.aap.komponenter.config.requiredConfigForKey
import kotlin.time.Duration.Companion.seconds

object AppConfig {
    // Matcher terminationGracePeriodSeconds i Nais-manifestet
    private val kubernetesTimeout = 30.seconds
    val shutdownTimeout = kubernetesTimeout - 2.seconds
    val shutdownGracePeriod = shutdownTimeout - 3.seconds
}

data class DbConfig(val jdbcUrl: String) {
    companion object {
        // Nais setter DB_JDBC_URL (med brukernavn, passord og SSL) fordi manifestet bruker envVarPrefix: DB
        fun fraMiljø() = DbConfig(jdbcUrl = requiredConfigForKey("DB_JDBC_URL"))
    }
}
