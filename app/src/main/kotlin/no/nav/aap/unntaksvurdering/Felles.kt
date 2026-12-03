package no.nav.aap.unntaksvurdering

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.jackson.JacksonConverter
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.util.TimeZone
import kotlin.time.Duration.Companion.seconds

object Metrics {
    val prometheus = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
}

object MdcKeys {
    const val CallId = "callId"
}

fun Route.actuator() {
    route("/actuator") {
        get("/metrics") { call.respondText(Metrics.prometheus.scrape()) }
        get("/live") { call.respond(HttpStatusCode.OK, "live") }
        get("/ready") { call.respond(HttpStatusCode.OK, "ready") }
    }
}

object DefaultJsonMapper {
    private val mapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .registerModule(JavaTimeModule())
        .setTimeZone(TimeZone.getTimeZone("Europe/Oslo"))
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    fun objectMapper(): ObjectMapper = mapper
}

object HttpKlient {
    fun lag(engine: HttpClientEngine = CIO.create()): HttpClient = HttpClient(engine) {
        expectSuccess = true
        install(HttpTimeout) {
            connectTimeoutMillis = 2.seconds.inWholeMilliseconds
            requestTimeoutMillis = 10.seconds.inWholeMilliseconds
        }
        install(ContentNegotiation) {
            register(ContentType.Application.Json, JacksonConverter(DefaultJsonMapper.objectMapper()))
        }
    }
}

@JvmInline
value class Personident private constructor(val verdi: String) {
    // Hindrer at fødselsnummer havner i logger via toString()
    override fun toString(): String = "Personident(***)"

    companion object {
        fun fraString(verdi: String?): Personident? =
            verdi?.takeIf { it.length == 11 && it.all(Char::isDigit) }?.let(::Personident)
    }
}
