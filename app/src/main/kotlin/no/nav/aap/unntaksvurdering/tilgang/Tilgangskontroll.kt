package no.nav.aap.unntaksvurdering.tilgang

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingContext
import no.nav.aap.komponenter.server.auth.token
import no.nav.aap.unntaksvurdering.Personident
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("Tilgangskontroll")

/**
 * Validerer personidenten og sjekker tilgang hos aap-tilgang med innlogget saksbehandlers token.
 * [block] kjøres bare når saksbehandler har tilgang til personen.
 * Ved avslag svarer vi 403 uten å avsløre om personen finnes hos oss.
 */
suspend fun RoutingContext.medTilgangTilPerson(
    personident: String?,
    tilgangGateway: TilgangGateway,
    block: suspend RoutingContext.(Personident) -> Unit,
) {
    val gyldigIdent = Personident.fraString(personident)
        ?: return call.respond(HttpStatusCode.BadRequest)

    val token = call.token()
    if (token.isClientCredentials()) {
        // Endepunktene er for saksbehandlere. Et M2M-token har ingen NAVident å sjekke tilgang for.
        return call.respond(HttpStatusCode.Forbidden)
    }

    if (!tilgangGateway.harTilgangTilPerson(gyldigIdent, token)) {
        logger.info("aap-tilgang avviste tilgang til person")
        return call.respond(HttpStatusCode.Forbidden)
    }
    block(gyldigIdent)
}
