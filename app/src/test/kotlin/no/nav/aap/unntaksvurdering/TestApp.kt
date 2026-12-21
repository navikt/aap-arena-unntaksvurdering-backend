package no.nav.aap.unntaksvurdering

import com.auth0.jwt.JWT
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.jackson.jackson
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import no.nav.aap.arenaoppslag.kontrakt.apiv1.HarHistorikkResponse
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.OidcToken
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.TokenProvider
import no.nav.aap.tilgang.Rolle
import no.nav.aap.unntaksvurdering.ansatt.AnsattInfoGateway
import no.nav.aap.unntaksvurdering.ansatt.AnsattNavnOgEnhet
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGatewayImpl
import no.nav.aap.unntaksvurdering.arenaoppslag.Unntaksvurderingskandidat
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.jobb.Kjøring
import no.nav.aap.unntaksvurdering.jobb.LederGateway
import no.nav.aap.unntaksvurdering.jobb.OpprettKandidaterJobb
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGateway
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGatewayImpl
import no.nav.aap.unntaksvurdering.oppgave.OppgaveIkkeOppdatertException
import no.nav.aap.unntaksvurdering.oppgave.Vurdering1112OppdatertHendelse
import no.nav.aap.unntaksvurdering.pdl.Navn
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.plugins.svarFeil
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.vurdering1112.Arenasaksnummer
import org.slf4j.LoggerFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import io.ktor.server.application.Application
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import no.nav.aap.unntaksvurdering.vilkar.BegrunnelseTilBrev
import no.nav.aap.unntaksvurdering.vilkar.VilkarVurdering
import no.nav.aap.unntaksvurdering.vurdering1112.OpprettResultat
import no.nav.aap.unntaksvurdering.vurdering1112.Sporing
import no.nav.aap.unntaksvurdering.vurdering1112.Behandling1112
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112Service
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Date
import kotlin.time.Duration.Companion.hours

private const val LOKAL_TRIGGER = "local:aap:trigger"
private const val TESTSAK_ÅPEN = "2024-101"
private const val TESTSAK_TIL_BESLUTNING = "2024-102"
private const val TESTSAK_SENDT_TILBAKE = "2024-103"

/**
 * Kjører appen lokalt med fakes for aap-tilgang, PDL, NOM/Norg2 og Texas. arenaoppslag og oppgave er fake med mindre
 * INTEGRASJON_ARENAOPPSLAG_URL eller INTEGRASJON_OPPGAVE_URL er satt.
 *
 * Database:
 * - DB_JDBC_URL satt: bruker den (f.eks. Postgres fra docker-compose.yml)
 * - ellers: starter Postgres med Testcontainers
 *
 * Kjør med run-konfigurasjonene i .run/.
 */
fun main() {
    val jdbcUrl = System.getenv("DB_JDBC_URL")?.takeIf { it.isNotBlank() } ?: startPostgresMedTestcontainers()

    System.setProperty("nais.token.introspection.endpoint", "http://texas.local/introspect")
    System.setProperty("TILLATTE_TRIGGERE", LOKAL_TRIGGER)

    val dataSource = Database.opprettDataSource(DbConfig(jdbcUrl))
    val arenaoppslagGateway = arenaoppslagGateway()
    val oppgaveGateway = oppgaveGateway()

    // Egen service mot samme database, bare for testsakene og dev-endepunktet
    Database.migrer(dataSource)
    val vurdering1112Service = Vurdering1112Service(Database(dataSource), arenaoppslagGateway, oppgaveGateway)
    runBlocking {
        try {
            opprettTestsaker(vurdering1112Service)
        } catch (e: OppgaveIkkeOppdatertException) {
            throw IllegalStateException(
                "aap-oppgave svarer ikke på ${System.getenv("INTEGRASJON_OPPGAVE_URL")}. Start oppgave sin TestApp først.",
                e,
            )
        }
    }

    embeddedServer(Netty, port = 8089) {
        server(
            dataSource = dataSource,
            arenaoppslagGateway = arenaoppslagGateway,
            tilgangGateway = LokaleFakes.tilgang,
            pdlGateway = LokaleFakes.pdl,
            ansattInfoGateway = LokaleFakes.ansattInfo,
            oppgaveGateway = oppgaveGateway,
            lederGateway = LokaleFakes.leder,
            texasHttpClient = LokaleFakes.texas,
        )
        devRoutes(vurdering1112Service, OpprettKandidaterJobb(vurdering1112Service, arenaoppslagGateway, LokaleFakes.leder))
    }.start(wait = true)
}

/**
 * Bare i TestApp, uten token:
 * - oppretter en 11-12-vurdering, som triggeren ellers gjør med M2M-token.
 *   Eksempel: `curl -XPOST localhost:8089/dev/11-12/2024-200/opprett`
 * - kjører den nattlige jobben én gang, uten nye forsøk. Eksempel: `curl -XPOST localhost:8089/dev/11-12/jobb/opprett-kandidater`
 */
private fun Application.devRoutes(vurdering1112Service: Vurdering1112Service, jobb: OpprettKandidaterJobb) {
    routing {
        post("/dev/11-12/jobb/opprett-kandidater") {
            when (val kjøring = jobb.kjørÉnGang()) {
                is Kjøring.Ferdig -> call.respond(
                    DevKjøringDto(kjøring.opprettet, kjøring.hoppetOver, kjøring.feilet.map { it.arenasaksnummer.verdi })
                )
                Kjøring.IkkeLeder, Kjøring.Avbrutt ->
                    call.svarFeil(HttpStatusCode.ServiceUnavailable, "Jobben ble ikke kjørt: $kjøring. Se loggen.")
            }
        }
        post("/dev/11-12/{saksnummer}/opprett") {
            val saksnummer = Arenasaksnummer.fraString(call.parameters["saksnummer"])
                ?: return@post call.svarFeil(HttpStatusCode.BadRequest, "Saksnummer må ha formatet år-løpenummer")
            when (val resultat = vurdering1112Service.opprett(saksnummer)) {
                is OpprettResultat.Opprettet -> call.respond(HttpStatusCode.Created, resultat.behandling.tilDevDto())
                is OpprettResultat.ÅpenBehandlingFinnes -> call.respond(HttpStatusCode.OK, resultat.behandling.tilDevDto())
                is OpprettResultat.VedtaketErBehandlet -> call.respond(HttpStatusCode.OK, resultat.behandling.tilDevDto())
                OpprettResultat.SakFinnesIkkeIArena -> call.svarFeil(HttpStatusCode.NotFound, "Fant ikke saken i Arena")
            }
        }
    }
}

private data class DevSakDto(val behandlingId: String, val arenasaksnummer: String, val status: String)
private data class DevKjøringDto(val opprettet: Int, val hoppetOver: Int, val feilet: List<String>)

private fun Behandling1112.tilDevDto() = DevSakDto(behandlingId.toString(), arenasaksnummer.verdi, status.name)

/**
 * Tre arenasaker med hver sin behandling i ulike tilstander. Lages bare når de ikke finnes fra før, så det går fint med varig database
 * fra docker-compose.
 */
private suspend fun opprettTestsaker(service: Vurdering1112Service) {
    val veileder = "Z999999"
    val beslutter = "Z888888"
    val vilkår = { VilkarVurdering(
        vilkårsvurdering = "Testvurdering fra TestApp",
        erIArbeid = false,
        erNærVedÅØkeArbeidsevnen = null,
        erNærVedÅKommeIArbeid = true,
        deltarPåOpplæringstiltak = false,
        opplæringstiltakSluttdato = null,
        begrunnelseTilBrev = BegrunnelseTilBrev.NÆR_Å_SKAFFE_ARBEID,
        brevtekst = "Brevtekst fra TestApp",
        sporing = Sporing(veileder, LocalDateTime.now()),
    ) }

    suspend fun opprett(saksnummer: String, oppsett: suspend (Behandling1112) -> Unit = {}) {
        val resultat = service.opprett(requireNotNull(Arenasaksnummer.fraString(saksnummer)))
        if (resultat is OpprettResultat.Opprettet) oppsett(resultat.behandling)
    }

    opprett(TESTSAK_ÅPEN)
    opprett(TESTSAK_TIL_BESLUTNING) { service.lagreVilkår(it, vilkår()) }
    opprett(TESTSAK_SENDT_TILBAKE) {
        service.lagreVilkår(it, vilkår())
        service.sendTilbake(it, beslutter, "Mangler kilder i vilkårsvurderingen")
    }
}

/**
 * Fake som standard. Med INTEGRASJON_ARENAOPPSLAG_URL satt (f.eks. http://localhost:8087 for arenaoppslag sin
 * TestApp) kalles en lokalt kjørende arenaoppslag med den ekte gatewayen.
 */
private fun arenaoppslagGateway(): ArenaoppslagGateway {
    val url = System.getenv("INTEGRASJON_ARENAOPPSLAG_URL")?.takeIf { it.isNotBlank() }
    if (url == null) {
        return LokaleFakes.arenaoppslag
    }
    if (System.getenv("INTEGRASJON_ARENAOPPSLAG_SCOPE").isNullOrBlank()) {
        System.setProperty("INTEGRASJON_ARENAOPPSLAG_SCOPE", "api://local.aap.arenaoppslag/.default")
    }
    // Lokalt finnes ingen Texas å veksle token hos. arenaoppslag sin TestApp godtar alle token, så vi sender
    // saksbehandlers token videre uendret, og lager et lokalt M2M-token når det ikke finnes noen saksbehandler.
    val videresendToken = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = currentToken
    }
    val lokaltM2mToken = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) = OidcToken(m2mToken())
    }
    return ArenaoppslagGatewayImpl(tokenProvider = videresendToken, m2mTokenProvider = lokaltM2mToken)
}

/**
 * Fake som standard. Med INTEGRASJON_OPPGAVE_URL satt (f.eks. http://localhost:8084 for oppgave sin TestApp) kalles
 * en lokalt kjørende oppgave med den ekte gatewayen.
 */
private fun oppgaveGateway(): OppgaveGateway {
    val url = System.getenv("INTEGRASJON_OPPGAVE_URL")?.takeIf { it.isNotBlank() }
    if (url == null) {
        return LokaleFakes.oppgave
    }
    if (System.getenv("INTEGRASJON_OPPGAVE_SCOPE").isNullOrBlank()) {
        System.setProperty("INTEGRASJON_OPPGAVE_SCOPE", "api://local.aap.oppgave/.default")
    }
    // Texas i oppgave sin TestApp godtar alle token, men endepunktet krever app-rollen i tokenet
    val lokaltM2mToken = object : TokenProvider {
        override fun getToken(scope: String?, currentToken: OidcToken?) =
            OidcToken(m2mToken(roller = listOf("oppdater-arena-1112-oppgaver")))
    }
    return OppgaveGatewayImpl(tokenProvider = lokaltM2mToken)
}

private fun startPostgresMedTestcontainers(): String {
    val postgres = PostgreSQLContainer("postgres:17").apply { start() }
    return "${postgres.jdbcUrl}&user=${postgres.username}&password=${postgres.password}"
}

private fun saksbehandlerToken(navIdent: String) = lokaltToken(
    JWTClaimsSet.Builder().subject("lokal-$navIdent").claim("oid", "lokal-oid-$navIdent").claim("NAVident", navIdent)
)

// M2M-token: sub og oid er like, og idtyp er "app"
private fun m2mToken(roller: List<String> = emptyList()) = lokaltToken(
    JWTClaimsSet.Builder().subject("lokal-app").claim("oid", "lokal-app").claim("idtyp", "app")
        .claim("azp_name", LOKAL_TRIGGER).claim("roles", roller)
)

private fun lokaltToken(claims: JWTClaimsSet.Builder): String =
    SignedJWT(
        JWSHeader(JWSAlgorithm.HS256),
        claims.expirationTime(Date(System.currentTimeMillis() + 8.hours.inWholeMilliseconds)).build(),
    ).apply { sign(MACSigner(ByteArray(32))) }.serialize()

private object LokaleFakes {
    // Gruppenavnene aap-saksbehandling bruker i lokale token (RollerLocal i lib/utils/lokaleBrukere.ts)
    val LOKALE_GRUPPER = mapOf(
        "beslutter-rolle" to Rolle.BESLUTTER,
        "veileder-rolle" to Rolle.SAKSBEHANDLER_OPPFOLGING,
        "saksbehandler-rolle" to Rolle.SAKSBEHANDLER_NASJONAL,
        "kvalitetssikrer-rolle" to Rolle.KVALITETSSIKRER,
        "les-rolle" to Rolle.LES,
        "drift-rolle" to Rolle.DRIFT,
        "produksjonsstyring-rolle" to Rolle.PRODUKSJONSSTYRING,
    )

    const val FNR_MED_TILGANG = "12345678901"
    const val FNR_UTEN_TILGANG = "10987654321"
    const val SAK_UTEN_TILGANG = "2024-2"
    const val SAK_SOM_IKKE_FINNES = "2024-404"

    // Texas sier at alle token er gyldige; signaturen sjekkes ikke lokalt
    val texas = HttpClient(MockEngine {
        respond("""{"active":true}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    }) { install(ContentNegotiation) { jackson() } }

    val tilgang = object : TilgangGateway {
        override suspend fun harTilgangTilPerson(personident: Personident, token: OidcToken) =
            personident.verdi != FNR_UTEN_TILGANG

        /**
         * Rollene følger `groups` i tokenet når det finnes. aap-saksbehandling lager lokale token med gruppenavn som
         * `beslutter-rolle` og `veileder-rolle` (se `lokaleBrukere.ts`), så «Bytt bruker» i saksbehandling gir
         * riktig rolle her. Tokenene TestApp skriver ut, har ingen grupper og får rolle ut fra NAV-identen.
         */
        override suspend fun hentRoller(token: OidcToken): Set<Rolle> {
            val grupper = JWT.decode(token.token()).getClaim("groups").asList(String::class.java).orEmpty()
            if (grupper.isNotEmpty()) return grupper.mapNotNull { LOKALE_GRUPPER[it] }.toSet()

            return when (token.navIdent()) {
                "Z888888" -> setOf(Rolle.BESLUTTER)
                else -> setOf(Rolle.SAKSBEHANDLER_OPPFOLGING)
            }
        }

        override fun close() {}
    }

    val pdl = object : PdlGateway {
        override suspend fun hentAlleIdenter(personident: Personident) = listOf(personident)
        override suspend fun hentNavn(personident: Personident) = Navn("Lokal", "Test", "Testesen")
        override fun close() {}
    }

    val ansattInfo = object : AnsattInfoGateway {
        override suspend fun hentNavnOgEnhet(navIdent: String) = when (navIdent) {
            "Z888888" -> AnsattNavnOgEnhet("Berit Beslutter", "Nav Arbeid og ytelser Innlandet")
            else -> AnsattNavnOgEnhet("Vera Veileder", "Nav Grünerløkka")
        }
        override fun close() {}
    }

    val arenaoppslag = object : ArenaoppslagGateway {
        override suspend fun harHistorikk(personident: Personident, token: OidcToken) = HarHistorikkResponse.ja

        override suspend fun hentPersonidentForSak(arenasaksnummer: Arenasaksnummer) = when (arenasaksnummer.verdi) {
            SAK_SOM_IKKE_FINNES -> null
            SAK_UTEN_TILGANG -> Personident.fraString(FNR_UTEN_TILGANG)
            else -> Personident.fraString(FNR_MED_TILGANG)
        }

        // Testsakene er med, så jobben hopper over dem fordi de har en åpen behandling
        override suspend fun hentUnntaksvurderingskandidater() = listOf(
            "2024-201" to 20101L,
            "2024-202" to 20201L,
            TESTSAK_ÅPEN to 10101L,
        ).map { (saksnummer, vedtakId) ->
            Unntaksvurderingskandidat(
                requireNotNull(Arenasaksnummer.fraString(saksnummer)),
                vedtakId,
                LocalDate.now().plusWeeks(6),
            )
        }

        override fun close() {}
    }

    val leder = object : LederGateway {
        override suspend fun erLeder() = true
        override fun close() {}
    }

    val oppgave = object : OppgaveGateway {
        private val logger = LoggerFactory.getLogger("LokalOppgave")

        override suspend fun oppdater(hendelse: Vurdering1112OppdatertHendelse) =
            logger.info("Fake oppgave mottok {} for behandling {}", hendelse.status, hendelse.referanse)

        override fun close() {}
    }
}
