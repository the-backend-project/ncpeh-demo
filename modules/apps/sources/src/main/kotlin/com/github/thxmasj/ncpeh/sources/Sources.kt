package com.github.thxmasj.ncpeh.sources

import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.util.JSONObjectUtils
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.text.ParseException
import java.time.Duration
import java.util.concurrent.Executors

/// Stubs of the national services the contact point collects a Patient Summary from, and of the eID the doctors of the
/// country of treatment and the citizens of Norway sign in with. They stand in for systems the contact point doesn't own, and serve the synthetic
/// [Patients]:
///
/// | Path                                        | Stands in for                                              |
/// |---------------------------------------------|------------------------------------------------------------|
/// | `GET /register/Patient`                     | The population register, which identifies the patient      |
/// | `GET /record/critical-information`          | The core health record: allergies, alerts and problems     |
/// | `GET /medications/MedicationStatement`      | The medication list                                        |
/// | `/eid/...`                                  | The eIDs of the doctors and of the citizens, see [Eid]     |
///
/// The national services take `identifier=urn:oid:2.16.578.1.12.4.1.4.1|<national identity number>`, and answer with a
/// FHIR R4 `searchset` bundle.
///
/// Usage: `ncpeh-sources` serves on `$PORT` until terminated. `ncpeh-sources generate-key` prints a new private key for
/// `EID_SIGNING_KEY`, as a JWK, and exits.
object Sources {

    /// @param eidIssuer           the issuer of the eID, or null for `http://localhost:<port>/eid`
    /// @param eidAuthorizationUrl where browsers are sent to sign in, or null for the issuer's `/authorize`, e.g. when
    ///                            the browser reaches the stubs at another address than the identity provider does
    /// @param eidClientId         the client id of the identity provider at the eID
    /// @param eidClientSecret     its secret, which the codes of the eID are also encrypted with a key derived from
    /// @param eidSigningKey       the private RSA key the eID signs the ID tokens with, which every instance must have
    ///                            the same of, or null for one made when the stubs start, which suits one instance
    ///                            that isn't restarted, as in the tests
    /// @param recordDelay         how long the health record of [Patients.RecordSlow] takes to answer
    data class Config(
        val eidIssuer: URI? = null,
        val eidAuthorizationUrl: URI? = null,
        val eidClientId: String = "idp",
        val eidClientSecret: String = "A_local_eid_secret",
        val eidSigningKey: RSAKey? = null,
        val recordDelay: Duration = Duration.ofSeconds(10),
    ) {
        companion object {
            fun fromEnvironment(env: Map<String, String>) = Config(
                eidIssuer = env["EID_ISSUER"]?.let(URI::create),
                eidAuthorizationUrl = env["EID_AUTHORIZATION_URL"]?.let(URI::create),
                eidClientId = env["EID_CLIENT_ID"] ?: "idp",
                eidClientSecret = env["EID_CLIENT_SECRET"] ?: "A_local_eid_secret",
                eidSigningKey = env["EID_SIGNING_KEY"]?.let(::signingKey),
                recordDelay = Duration.ofMillis(env["RECORD_DELAY_MILLIS"]?.toLong() ?: 10_000),
            )

            private fun signingKey(jwk: String): RSAKey {
                val key = try {
                    RSAKey.parse(jwk)
                } catch (e: ParseException) {
                    throw IllegalArgumentException("EID_SIGNING_KEY must be a private RSA key as a JWK: ${e.message}")
                }
                require(key.isPrivate && key.keyID != null) { "EID_SIGNING_KEY must be a private RSA key with a key id" }
                return key
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "generate-key")
            return println(Eid.generateKey().toJSONString())
        val port = System.getenv("PORT")?.toInt() ?: 8080
        val server = start(port, Config.fromEnvironment(System.getenv()))
        println("Listening on port ${server.address.port}")
        Runtime.getRuntime().addShutdownHook(Thread { server.stop(1) })
    }

    /// Starts the stubs on the port, or on a free one for 0, e.g. in the tests of the API, and returns the server, whose
    /// `address.port` is the port and which [HttpServer.stop] stops
    fun start(port: Int, config: Config = Config()): HttpServer {
        val server = HttpServer.create(InetSocketAddress(port), 0)
        // A thread for each request, so that the slow health record doesn't hold up the others
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        val issuer = config.eidIssuer ?: URI.create("http://localhost:${server.address.port}/eid")
        val eid = Eid(issuer, config.eidAuthorizationUrl, config.eidClientId, config.eidClientSecret, config.eidSigningKey ?: Eid.generateKey())
        server.createContext("/health") { respond(it, 200, "text/plain", "OK") }
        server.createContext("/register/Patient") { exchange -> national(exchange) { p -> listOf(Fhir.patient(p)) } }
        server.createContext("/record/critical-information") { exchange ->
            national(exchange) { p ->
                if (p.recordSlow)
                    Thread.sleep(config.recordDelay)
                Fhir.criticalInformation(p)
            }
        }
        server.createContext("/medications/MedicationStatement") { exchange ->
            national(exchange) { p ->
                if (p.medicationsFail)
                    throw Unavailable("The medication list is unavailable")
                Fhir.medicationStatements(p)
            }
        }
        server.createContext("/eid") { eid.handle(it) }
        server.start()
        return server
    }

    private class Unavailable(message: String) : RuntimeException(message)

    /// Serves a search of a national service by the identifier of the patient, with the resources of a known patient and
    /// none of an unknown one
    private fun national(exchange: HttpExchange, resources: (PatientData) -> List<Map<String, Any>>) {
        exchange.use {
            if (exchange.requestMethod != "GET")
                return fhir(exchange, 405, Fhir.operationOutcome("not-supported", "Only GET is supported"))
            val identifier = identifier(query(exchange.requestURI.rawQuery)["identifier"])
                ?: return fhir(exchange, 400, Fhir.operationOutcome("invalid", "identifier must be $IdentifierFormat"))
            val patient = Fhir.patients[identifier] ?: return fhir(exchange, 200, Fhir.searchset(emptyList()))
            try {
                fhir(exchange, 200, Fhir.searchset(resources(patient)))
            } catch (e: Unavailable) {
                fhir(exchange, 503, Fhir.operationOutcome("transient", e.message!!))
            }
        }
    }

    private const val IdentifierFormat = "${Patients.IdentifierSystem}|<11 digits>"

    /// The national identity number of an identifier search parameter of the national identity numbers' system
    private fun identifier(parameter: String?): String? {
        val (system, value) = parameter?.split('|', limit = 2)?.takeIf { it.size == 2 } ?: return null
        return value.takeIf { system == Patients.IdentifierSystem && it.matches(Regex("[0-9]{11}")) }
    }

    private fun fhir(exchange: HttpExchange, status: Int, resource: Map<String, Any>) =
        respond(exchange, status, "application/fhir+json", JSONObjectUtils.toJSONString(resource))
}

/// The parameters of a query or a form, the first of each name
internal fun query(raw: String?): Map<String, String> {
    val parameters = LinkedHashMap<String, String>()
    for (pair in raw.orEmpty().split('&')) {
        if (pair.isEmpty())
            continue
        val parts = pair.split('=', limit = 2)
        try {
            parameters.putIfAbsent(URLDecoder.decode(parts[0], UTF_8), URLDecoder.decode(parts.getOrElse(1) { "" }, UTF_8))
        } catch (_: IllegalArgumentException) {
            // A malformed escape: the parameter is left out, as if it wasn't given
        }
    }
    return parameters
}

internal fun respond(exchange: HttpExchange, status: Int, contentType: String, body: String, headers: Map<String, String> = emptyMap()) {
    val bytes = body.toByteArray(UTF_8)
    exchange.responseHeaders.add("Content-Type", if (contentType.startsWith("text/")) "$contentType;charset=UTF-8" else contentType)
    headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
    exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty())
        exchange.responseBody.write(bytes)
    exchange.close()
}
