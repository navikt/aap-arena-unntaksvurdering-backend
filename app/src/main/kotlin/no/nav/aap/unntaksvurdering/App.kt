package no.nav.aap.unntaksvurdering

import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.jackson.JacksonConverter
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.path
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.launch
import no.nav.aap.komponenter.miljo.Miljø
import no.nav.aap.komponenter.server.auth.IdentityProvider
import no.nav.aap.komponenter.server.authentication
import no.nav.aap.unntaksvurdering.Metrics.prometheus
import no.nav.aap.unntaksvurdering.ansatt.AnsattInfoGateway
import no.nav.aap.unntaksvurdering.ansatt.AnsattInfoGatewayImpl
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGateway
import no.nav.aap.unntaksvurdering.arenaoppslag.ArenaoppslagGatewayImpl
import no.nav.aap.unntaksvurdering.arenaoppslag.arenaRoutes
import no.nav.aap.unntaksvurdering.database.Database
import no.nav.aap.unntaksvurdering.jobb.LederGateway
import no.nav.aap.unntaksvurdering.jobb.NaisLederGateway
import no.nav.aap.unntaksvurdering.jobb.OpprettKandidaterJobb
import no.nav.aap.unntaksvurdering.jobb.devJobbRoutes
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGateway
import no.nav.aap.unntaksvurdering.oppgave.OppgaveGatewayImpl
import no.nav.aap.unntaksvurdering.pdl.PdlGateway
import no.nav.aap.unntaksvurdering.pdl.PdlGatewayImpl
import no.nav.aap.unntaksvurdering.plugins.statusPages
import no.nav.aap.unntaksvurdering.tilgang.TilgangGateway
import no.nav.aap.unntaksvurdering.tilgang.TilgangGatewayImpl
import no.nav.aap.unntaksvurdering.vurdering1112.Vurdering1112Service
import no.nav.aap.unntaksvurdering.vurdering1112.vurdering1112Routes
import org.slf4j.LoggerFactory
import java.util.UUID
import javax.sql.DataSource

private val logger = LoggerFactory.getLogger("App")

fun main() {
    Thread.currentThread().setUncaughtExceptionHandler { _, e -> logger.error("Uhåndtert feil", e) }
    embeddedServer(Netty, configure = {
        shutdownGracePeriod = AppConfig.shutdownGracePeriod.inWholeMilliseconds
        shutdownTimeout = AppConfig.shutdownTimeout.inWholeMilliseconds
        connector { port = 8080 }
    }, module = {
        server(
            dataSource = Database.opprettDataSource(DbConfig.fraMiljø()),
            arenaoppslagGateway = ArenaoppslagGatewayImpl(),
            tilgangGateway = TilgangGatewayImpl(),
            pdlGateway = PdlGatewayImpl(),
            ansattInfoGateway = AnsattInfoGatewayImpl(),
            oppgaveGateway = OppgaveGatewayImpl(),
            lederGateway = NaisLederGateway(),
        )
    }).start(wait = true)
}

fun Application.server(
    dataSource: DataSource,
    arenaoppslagGateway: ArenaoppslagGateway,
    tilgangGateway: TilgangGateway,
    pdlGateway: PdlGateway,
    ansattInfoGateway: AnsattInfoGateway,
    oppgaveGateway: OppgaveGateway,
    lederGateway: LederGateway,
    texasHttpClient: HttpClient? = null,
    // Den nattlige jobben og dev-endepunktet for den er bare skrudd på i dev inntil videre
    erDev: Boolean = Miljø.erDev(),
) {
    Database.migrer(dataSource)
    val database = Database(dataSource)

    statusPages()
    install(MicrometerMetrics) { registry = prometheus }
    install(ContentNegotiation) {
        register(ContentType.Application.Json, JacksonConverter(DefaultJsonMapper.objectMapper(), true))
    }
    install(CallId) {
        retrieveFromHeader(HttpHeaders.XCorrelationId)
        generate { UUID.randomUUID().toString() }
    }
    install(CallLogging) {
        callIdMdc(MdcKeys.CallId)
        disableDefaultColors()
        filter { call -> !call.request.path().startsWith("/actuator") }
    }

    authentication(listOf(IdentityProvider.ENTRA_ID), texasHttpClient)

    val vurdering1112Service = Vurdering1112Service(database, arenaoppslagGateway, oppgaveGateway)
    val opprettKandidaterJobb = OpprettKandidaterJobb(vurdering1112Service, arenaoppslagGateway, lederGateway)

    routing {
        actuator()
        authenticate(IdentityProvider.ENTRA_ID.value) {
            route("/api") {
                arenaRoutes(arenaoppslagGateway, tilgangGateway)
                vurdering1112Routes(vurdering1112Service, tilgangGateway, pdlGateway, ansattInfoGateway, AppConfig.tillatteTriggere())
                if (erDev) devJobbRoutes(opprettKandidaterJobb, AppConfig.tillatteTriggere())
            }
        }
    }

    monitor.subscribe(ApplicationStopped) {
        (dataSource as? HikariDataSource)?.close()
        arenaoppslagGateway.close()
        tilgangGateway.close()
        pdlGateway.close()
        ansattInfoGateway.close()
        oppgaveGateway.close()
        lederGateway.close()
    }

    // Kjører i applikasjonens scope og stoppes sammen med den
    if (erDev) launch { opprettKandidaterJobb.kjørHverNatt() }
}
