package no.nav.aap.unntaksvurdering

import no.nav.aap.komponenter.config.configForKey
import no.nav.aap.komponenter.config.requiredConfigForKey
import kotlin.time.Duration.Companion.seconds

object AppConfig {
    // Matcher terminationGracePeriodSeconds i Nais-manifestet
    private val kubernetesTimeout = 30.seconds
    val shutdownTimeout = kubernetesTimeout - 2.seconds
    val shutdownGracePeriod = shutdownTimeout - 3.seconds

    /**
     * Apper (`azp_name`, f.eks. `dev-gcp:aap:min-app`) som kan opprette 11-12-vurderinger med M2M-token.
     * Kommaseparert. Tom liste betyr at ingen slipper inn.
     */
    fun tillatteTriggere(): Set<String> =
        configForKey("TILLATTE_TRIGGERE").orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

data class DbConfig(val jdbcUrl: String, val maksPoolstørrelse: Int = 10) {
    companion object {
        // Nais setter DB_JDBC_URL (med brukernavn, passord og SSL) fordi manifestet bruker envVarPrefix: DB
        fun fraMiljø() = DbConfig(
            jdbcUrl = requiredConfigForKey("DB_JDBC_URL"),
            // db-f1-micro i dev har rundt 22 ledige connections, og deploy kjører én pod ekstra en kort stund
            maksPoolstørrelse = configForKey("DB_POOL_SIZE")?.toInt() ?: 10,
        )
    }
}
