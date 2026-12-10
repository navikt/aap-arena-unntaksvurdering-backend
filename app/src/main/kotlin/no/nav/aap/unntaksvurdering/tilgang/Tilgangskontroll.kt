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
import java.util.UUID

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
 * Slår opp behandlingen og sjekker tilgang til personen som ble lagret da den ble opprettet. [block] kjøres bare
 * når saksbehandler har tilgang.
 *
 * Mangler behandlingen, eller hører den til en annen arenasak, svarer vi 404 før tilgangssjekken, så frontend kan
 * skille «ikke opprettet» fra «ingen tilgang». Det betyr at alle med gyldig saksbehandlertoken kan se om en
 * behandling finnes hos oss, men ikke noe mer.
 */
suspend fun RoutingContext.medTilgangTilBehandling(
    arenasaksnummer: String?,
    behandlingId: String?,
    vurdering1112Service: Vurdering1112Service,
    tilgangGateway: TilgangGateway,
    block: suspend RoutingContext.(Vurdering1112) -> Unit,
) {
    val saksnummer = Arenasaksnummer.fraString(arenasaksnummer)
        ?: return call.svarFeil(HttpStatusCode.BadRequest, UGYLDIG_SAKSNUMMER)
    val id = behandlingId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: return call.svarFeil(HttpStatusCode.BadRequest, "behandlingId må være en UUID")

    if (call.token().isClientCredentials()) {
        return call.svarFeil(HttpStatusCode.Forbidden, KREVER_SAKSBEHANDLERTOKEN)
    }

    val vurdering1112 = vurdering1112Service.hent(id)?.takeIf { it.arenasaksnummer == saksnummer }
        ?: return call.svarFeil(HttpStatusCode.NotFound, "Fant ingen behandling med behandlingId på saken")

    if (!harSaksbehandlerTilgang(vurdering1112.personident, tilgangGateway)) return
    block(vurdering1112)
}

/**
 * Henter alle behandlinger på arenasaken og sjekker tilgang til personen saken tilhører. [block] kjøres bare når
 * saksbehandler har tilgang. Ingen behandlinger gir 404, som i [medTilgangTilBehandling].
 */
suspend fun RoutingContext.medTilgangTilArenasak(
    arenasaksnummer: String?,
    vurdering1112Service: Vurdering1112Service,
    tilgangGateway: TilgangGateway,
    block: suspend RoutingContext.(Arenasaksnummer, List<Vurdering1112>) -> Unit,
) {
    val saksnummer = Arenasaksnummer.fraString(arenasaksnummer)
        ?: return call.svarFeil(HttpStatusCode.BadRequest, UGYLDIG_SAKSNUMMER)

    if (call.token().isClientCredentials()) {
        return call.svarFeil(HttpStatusCode.Forbidden, KREVER_SAKSBEHANDLERTOKEN)
    }

    val behandlinger = vurdering1112Service.hentAlle(saksnummer)
    if (behandlinger.isEmpty()) {
        return call.svarFeil(HttpStatusCode.NotFound, "Fant ingen behandling for saken")
    }

    // En arenasak tilhører én person. Ulike identer på behandlingene er samme person med nytt nummer, så vi sjekker
    // tilgang med identen på den nyeste.
    if (!harSaksbehandlerTilgang(behandlinger.last().personident, tilgangGateway)) return
    block(saksnummer, behandlinger)
}

private const val UGYLDIG_SAKSNUMMER = "Saksnummer må ha formatet år-løpenummer"
private const val KREVER_SAKSBEHANDLERTOKEN = "Endepunktet krever saksbehandlertoken"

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
        call.svarFeil(HttpStatusCode.Forbidden, KREVER_SAKSBEHANDLERTOKEN)
        return false
    }
    if (!tilgangGateway.harTilgangTilPerson(personident, token)) {
        logger.info("aap-tilgang avviste tilgang til person")
        call.svarFeil(HttpStatusCode.Forbidden, "Ingen tilgang til personen")
        return false
    }
    return true
}
