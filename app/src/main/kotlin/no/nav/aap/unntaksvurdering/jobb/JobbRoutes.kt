package no.nav.aap.unntaksvurdering.jobb

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import no.nav.aap.unntaksvurdering.plugins.svarFeil
import no.nav.aap.unntaksvurdering.tilgang.medTilgangForTrigger

data class KjøringDto(val opprettet: Int, val hoppetOver: Int, val feilet: List<String>)

fun Kjøring.Ferdig.tilDto() = KjøringDto(opprettet, hoppetOver, feilet.map { it.arenasaksnummer.verdi })

/**
 * Bare i dev: kjører den nattlige jobben én gang, uten nye forsøk. Krever M2M-token fra en app i [tillatteTriggere],
 * f.eks. azure-token-generator.
 *
 * Spør ikke elector, så kallet virker uansett hvilken pod det treffer. Det er trygt sammen med den nattlige
 * kjøringen, fordi saken bare får én behandling per vedtak.
 */
fun Route.devJobbRoutes(jobb: OpprettKandidaterJobb, tillatteTriggere: Set<String>) {
    post("/dev/jobb/opprett-kandidater") {
        medTilgangForTrigger(tillatteTriggere) {
            when (val kjøring = jobb.kjørÉnGang(sjekkLeder = false)) {
                is Kjøring.Ferdig -> call.respond(kjøring.tilDto())
                Kjøring.IkkeLeder, Kjøring.Avbrutt ->
                    call.svarFeil(HttpStatusCode.ServiceUnavailable, "Jobben ble ikke kjørt: $kjøring. Se loggen.")
            }
        }
    }
}
