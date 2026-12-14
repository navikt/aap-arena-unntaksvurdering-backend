import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("aap.conventions")
    alias(libs.plugins.shadow)
    alias(libs.plugins.ktor)
    application
}

application {
    mainClass.set("no.nav.aap.unntaksvurdering.AppKt")
}

dependencies {
    // Overstyr versjoner ktor og logstash setter, for å få sikkerhetsfikser
    implementation(platform(libs.netty.bom))
    implementation(platform(libs.jackson.bom))
    implementation(platform(libs.jackson3.bom))

    implementation(libs.kelvin.server)
    implementation(libs.kelvin.infrastructure)
    implementation(libs.tilgang.api.kontrakt)
    implementation(libs.arenaoppslag.kontrakt)

    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.auth.jwt)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.metrics.micrometer)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.serialization.jackson)

    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)

    implementation(libs.jackson.datatype.jsr310)
    implementation(libs.jackson.module.kotlin)

    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.logback.classic)
    runtimeOnly(libs.logstash.logback.encoder)

    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.caffeine)
    implementation(libs.openhtmltopdf.pdfbox)
    implementation(libs.openhtmltopdf.slf4j)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.database.postgresql)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.nimbus.jose.jwt)
    testImplementation(libs.pdfbox)
    testImplementation(libs.assertj.core)
    testImplementation(libs.testcontainers.postgresql)
}

tasks {
    register<JavaExec>("runTestApp") {
        description = "Kjører TestApp lokalt med fakes. Uten DB_JDBC_URL startes Postgres med Testcontainers."
        group = "application"
        classpath = sourceSets["test"].runtimeClasspath
        mainClass.set("no.nav.aap.unntaksvurdering.TestAppKt")
    }

    withType<ShadowJar> {
        duplicatesStrategy = DuplicatesStrategy.WARN
        mergeServiceFiles()
        filesMatching(listOf("META-INF/io.netty.*", "META-INF/services/**", "META-INF/maven/**")) {
            duplicatesStrategy = DuplicatesStrategy.INCLUDE
        }
        listOf("*.SF", "*.DSA", "*.RSA", "*NOTICE*", "*LICENSE*", "*DEPENDENCIES*", "*README*", "*COPYRIGHT*")
            .forEach { pattern -> exclude("META-INF/$pattern") }
    }
}
