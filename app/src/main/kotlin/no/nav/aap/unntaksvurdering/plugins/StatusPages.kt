package no.nav.aap.unntaksvurdering.plugins

import com.fasterxml.jackson.core.JacksonException
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import no.nav.aap.unntaksvurdering.oppgave.OppgaveIkkeOppdatertException
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("StatusPages")

/**
 * Felles feilformat. Frontend forventer JSON på alle svar, også feil.
 */
data class FeilResponse(val melding: String)

suspend fun ApplicationCall.svarFeil(status: HttpStatusCode, melding: String) = respond(status, FeilResponse(melding))

fun Application.statusPages() {
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is BadRequestException, is JacksonException -> {
                    // Logger ikke meldingen, den kan inneholde request-body med fødselsnummer
                    logger.info("Ugyldig request: {}", cause.javaClass.simpleName)
                    call.svarFeil(HttpStatusCode.BadRequest, "Ugyldig request")
                }

                is OppgaveIkkeOppdatertException -> {
                    logger.error("Kunne ikke oppdatere oppgave, endringen er rullet tilbake", cause)
                    call.svarFeil(
                        HttpStatusCode.ServiceUnavailable,
                        "Kunne ikke oppdatere oppgave. Endringen er ikke lagret, prøv igjen.",
                    )
                }

                else -> {
                    logger.error("Uhåndtert feil", cause)
                    call.svarFeil(HttpStatusCode.InternalServerError, "Intern feil")
                }
            }
        }

        // Svar Ktor lager selv uten body: ukjent sti, feil metode, eller 401 fra autentiseringen
        status(HttpStatusCode.NotFound) { call, status -> call.svarFeil(status, "Fant ikke ressursen") }
        status(HttpStatusCode.MethodNotAllowed) { call, status -> call.svarFeil(status, "Metoden er ikke tillatt") }
        status(HttpStatusCode.Unauthorized) { call, status -> call.svarFeil(status, "Mangler gyldig token") }
    }
}
