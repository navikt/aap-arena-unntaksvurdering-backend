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

data class DbConfig(val jdbcUrl: String) {
    companion object {
        // Nais setter DB_JDBC_URL (med brukernavn, passord og SSL) fordi manifestet bruker envVarPrefix: DB
        fun fraMiljø() = DbConfig(jdbcUrl = requiredConfigForKey("DB_JDBC_URL"))
    }
}
