package no.nav.aap.unntaksvurdering.utils

import org.slf4j.LoggerFactory

object AuditLog {
    val logger = LoggerFactory.getLogger("audit-log")

    fun logÅpnetSak(saksbehandlerIdent: String, brukerFnr: String, saksnummer: String) {
        logMessage(
            message = "Åpnet behendling av § 11-12 for sak $saksnummer",
            type = "access",
            saksbehandlerIdent = saksbehandlerIdent,
            brukerFnr = brukerFnr,
        )
    }

    fun logVurdering(saksbehandlerIdent: String, brukerFnr: String, saksnummer: String) {
        logMessage(
            message = "Vurderte § 11-12 for sak $saksnummer",
            type = "create",
            saksbehandlerIdent = saksbehandlerIdent,
            brukerFnr = brukerFnr,
        )
    }

    fun logBeslutting(saksbehandlerIdent: String, brukerFnr: String, saksnummer: String) {
        logMessage(
            message = "Besluttet § 11-12 for sak $saksnummer",
            type = "create",
            saksbehandlerIdent = saksbehandlerIdent,
            brukerFnr = brukerFnr,
        )
    }

    private fun logMessage(message: String, saksbehandlerIdent: String, brukerFnr: String, type: String) {
        logger.info("CEF:0|KELVIN|arenaunntaksvurdering|1.0|audit:$type|Sporingslogg|INFO|suid=${saksbehandlerIdent} duid=${brukerFnr} end=${System.currentTimeMillis()} msg=${message}")
    }
}