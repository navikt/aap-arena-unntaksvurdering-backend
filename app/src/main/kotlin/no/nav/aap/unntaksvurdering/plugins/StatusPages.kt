package no.nav.aap.unntaksvurdering.plugins

import com.fasterxml.jackson.core.JacksonException
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("StatusPages")

data class FeilResponse(val melding: String)

fun Application.statusPages() {
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is BadRequestException, is JacksonException -> {
                    // Logger ikke meldingen, den kan inneholde request-body med fødselsnummer
                    logger.info("Ugyldig request: {}", cause.javaClass.simpleName)
                    call.respond(HttpStatusCode.BadRequest, FeilResponse("Ugyldig request"))
                }

                else -> {
                    logger.error("Uhåndtert feil", cause)
                    call.respond(HttpStatusCode.InternalServerError, FeilResponse("Intern feil"))
                }
            }
        }
    }
}
