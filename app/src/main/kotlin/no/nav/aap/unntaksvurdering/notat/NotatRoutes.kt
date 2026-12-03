package no.nav.aap.unntaksvurdering.notat

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import no.nav.aap.komponenter.server.auth.bruker
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.tilgang.medTilgangTilPerson
import java.time.LocalDateTime

data class LagreNotatRequest(val personident: String, val tekst: String)
data class LagreNotatResponse(val id: Long)
data class HentNotaterRequest(val personident: String)
data class NotatDto(val id: Long, val tekst: String, val opprettetAv: String, val opprettetTid: LocalDateTime)

private const val MAKS_TEKSTLENGDE = 4000

// Fødselsnummer sendes i body, aldri i URL, så det ikke havner i access-logger
fun Route.notatRoutes(notatService: NotatService, tilgangGateway: TilgangGateway) {
    route("/notat") {
        post {
            val request = call.receive<LagreNotatRequest>()
            if (request.tekst.isBlank() || request.tekst.length > MAKS_TEKSTLENGDE) {
                return@post call.respond(HttpStatusCode.BadRequest)
            }
            medTilgangTilPerson(request.personident, tilgangGateway) { personident ->
                val id = notatService.lagre(personident, request.tekst, call.bruker().ident)
                call.respond(HttpStatusCode.Created, LagreNotatResponse(id))
            }
        }

        post("/hent") {
            val request = call.receive<HentNotaterRequest>()
            medTilgangTilPerson(request.personident, tilgangGateway) { personident ->
                val notater = notatService.hent(personident).map {
                    NotatDto(it.id, it.tekst, it.opprettetAv, it.opprettetTid)
                }
                call.respond(notater)
            }
        }
    }
}
