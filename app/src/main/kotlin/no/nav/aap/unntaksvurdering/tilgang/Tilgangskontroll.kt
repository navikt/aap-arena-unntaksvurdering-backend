package no.nav.aap.unntaksvurdering.tilgang

import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.routing.RoutingContext
import no.nav.aap.komponenter.server.auth.token
import no.nav.aap.unntaksvurdering.Personident
import no.nav.aap.unntaksvurdering.plugins.svarFeil
import no.nav.aap.unntaksvurdering.vurdering1112.Arenasaksnummer
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112Service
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
        ?: return call.svarFeil(HttpStatusCode.BadRequest, "Ugyldig personident")

    if (!harSaksbehandlerTilgang(gyldigIdent, tilgangGateway)) return
    block(gyldigIdent)
}

/**
 * Slår opp 11-12-vurderingen på arenasaksnummeret og sjekker tilgang til personen som ble lagret da saken
 * ble opprettet. [block] kjøres bare når saksbehandler har tilgang.
 *
 * Mangler saken, svarer vi 404 før tilgangssjekken, så frontend kan skille «ikke opprettet» fra «ingen tilgang».
 * Det betyr at alle med gyldig saksbehandlertoken kan se om et saksnummer finnes hos oss, men ikke noe mer.
 */
suspend fun RoutingContext.medTilgangTilSak(
    arenasaksnummer: String?,
    vurdering1112Service: Vurdering1112Service,
    tilgangGateway: TilgangGateway,
    block: suspend RoutingContext.(Vurdering1112) -> Unit,
) {
    val saksnummer = Arenasaksnummer.fraString(arenasaksnummer)
        ?: return call.svarFeil(HttpStatusCode.BadRequest, "Saksnummer må ha formatet år-løpenummer")

    if (call.token().isClientCredentials()) {
        return call.svarFeil(HttpStatusCode.Forbidden, "Endepunktet krever saksbehandlertoken")
    }

    val vurdering1112 = vurdering1112Service.hent(saksnummer)
        ?: return call.svarFeil(HttpStatusCode.NotFound, "Fant ingen 11-12-vurdering for saken")

    if (!harSaksbehandlerTilgang(vurdering1112.personident, tilgangGateway)) return
    block(vurdering1112)
}

/**
 * For maskin-til-maskin-kall fra triggere. Godtar bare M2M-token fra apper i [tillatteApper] (`azp_name`).
 */
suspend fun RoutingContext.medTilgangForTrigger(
    tillatteApper: Set<String>,
    block: suspend RoutingContext.() -> Unit,
) {
    if (!call.token().isClientCredentials()) {
        return call.svarFeil(HttpStatusCode.Forbidden, "Endepunktet krever maskin-til-maskin-token")
    }

    val azpName = call.principal<JWTPrincipal>()?.getClaim("azp_name", String::class)
    if (azpName == null || azpName !in tillatteApper) {
        logger.warn("Avviste M2M-kall fra app som ikke er på listen over tillatte triggere: {}", azpName)
        return call.svarFeil(HttpStatusCode.Forbidden, "Appen har ikke lov til å opprette 11-12-vurderinger")
    }
    block()
}

private suspend fun RoutingContext.harSaksbehandlerTilgang(
    personident: Personident,
    tilgangGateway: TilgangGateway,
): Boolean {
    val token = call.token()
    if (token.isClientCredentials()) {
        // Endepunktene er for saksbehandlere. Et M2M-token har ingen NAVident å sjekke tilgang for.
        call.svarFeil(HttpStatusCode.Forbidden, "Endepunktet krever saksbehandlertoken")
        return false
    }
    if (!tilgangGateway.harTilgangTilPerson(personident, token)) {
        logger.info("aap-tilgang avviste tilgang til person")
        call.svarFeil(HttpStatusCode.Forbidden, "Ingen tilgang til personen")
        return false
    }
    return true
}
