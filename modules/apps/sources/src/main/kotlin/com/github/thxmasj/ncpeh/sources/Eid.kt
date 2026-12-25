package com.github.thxmasj.ncpeh.sources

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.DirectDecrypter
import com.nimbusds.jose.crypto.DirectEncrypter
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.EncryptedJWT
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.ParseException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/// A stub of an eID, an OpenID Connect provider which the identity provider of the demo signs people in with, as its
/// upstream provider: the doctors of the country of treatment, for the treatment app, and the citizens of Norway, the
/// patients of the stubs, for the citizen portal. It stands in for the eIDs of both countries, as the identity provider
/// has one upstream provider. A person signs in by choosing one of the fictional people on a page, without a password.
/// The subject of a citizen is their national identity number, which the identity provider passes on as the subject of
/// its own ID token; that of a doctor is an id of the eID. It has one client, the identity provider, which
/// authenticates with HTTP Basic and must use PKCE with S256, as the identity provider does.
///
/// It keeps no state, so that any instance, also one started after the code was issued, can redeem a code and sign the
/// ID token the same way. A code holds the person, the redirect URI, the PKCE challenge, the nonce and the expiry,
/// encrypted with a key derived from the client's secret, which the instances share, and the ID tokens are signed with
/// a key the instances are given. As it remembers no code, a code can be redeemed more than once within its 60 seconds,
/// which a real provider must not allow, but which is acceptable for a stub with made-up people.
///
/// | Path                                   | What                                                          |
/// |----------------------------------------|---------------------------------------------------------------|
/// | `/eid/.well-known/openid-configuration` | Discovery                                                    |
/// | `/eid/jwks`                            | The public key the ID tokens are signed with                  |
/// | `/eid/authorize`                       | The page the person chooses who to sign in as on              |
/// | `/eid/authorize/choose`                | Signs the person in, and redirects back with a code           |
/// | `/eid/token`                           | Redeems a code for an ID token, within 60 seconds             |
///
/// @param key the private RSA key the ID tokens are signed with, the same on every instance
internal class Eid(
    private val issuer: URI,
    authorizationUrl: URI?,
    private val clientId: String,
    private val clientSecret: String,
    private val key: RSAKey,
) {

    private val authorizationEndpoint = authorizationUrl ?: URI.create("$issuer/authorize")
    private val codeKey = codeKey(clientSecret)
    private val random = SecureRandom()

    /// Someone who can sign in, with their email address, if the eID has one
    private data class Person(val subject: String, val name: String, val email: String?)

    /// What a code holds, which the token request must match
    private data class Grant(val redirectUri: String, val challenge: String, val nonce: String?, val person: Person, val expires: Instant)

    private val doctors = listOf(
        Person("se-hcp-1001", "Dr. Astrid Lindqvist", "astrid.lindqvist@vardcentral.example.se"),
        Person("se-hcp-1002", "Dr. Erik Johansson", "erik.johansson@akuten.example.se"),
    )

    /// The patients of the stubs, by their national identity numbers
    private val citizens = Fhir.patients.values.map { Person(it.identifier, "${it.given} ${it.family}", null) }

    /// Everyone, by the index the page chooses them by
    private val people = doctors + citizens

    fun handle(exchange: HttpExchange) {
        exchange.use {
            when (exchange.requestURI.path.removePrefix("/eid")) {
                "/.well-known/openid-configuration" -> json(exchange, 200, discovery())
                "/jwks" -> respond(exchange, 200, "application/json", JWKSet(key.toPublicJWK()).toString())
                "/authorize" -> authorize(exchange, choose = false)
                "/authorize/choose" -> authorize(exchange, choose = true)
                "/token" -> token(exchange)
                else -> respond(exchange, 404, "text/plain", "Not found")
            }
        }
    }

    private fun discovery() = mapOf(
        "issuer" to issuer.toString(),
        "authorization_endpoint" to authorizationEndpoint.toString(),
        "token_endpoint" to "$issuer/token",
        "jwks_uri" to "$issuer/jwks",
        "response_types_supported" to listOf("code"),
        "subject_types_supported" to listOf("public"),
        "id_token_signing_alg_values_supported" to listOf("RS256"),
        "scopes_supported" to listOf("openid", "email", "profile"),
        "code_challenge_methods_supported" to listOf("S256"),
        "token_endpoint_auth_methods_supported" to listOf("client_secret_basic"),
        "grant_types_supported" to listOf("authorization_code"),
    )

    /// The page the doctor chooses on, or, with `choose`, the doctor chosen signed in. The request is checked the same
    /// way both times, as the choice comes with the parameters of the request again.
    private fun authorize(exchange: HttpExchange, choose: Boolean) {
        val parameters = query(exchange.requestURI.rawQuery)
        if (parameters["client_id"] != clientId)
            return respond(exchange, 400, "text/plain", "Unknown client")
        val redirectUri = parameters["redirect_uri"]?.takeIf(::isRedirectUri)
            ?: return respond(exchange, 400, "text/plain", "redirect_uri must be an absolute http or https URI")
        val state = parameters["state"]
        if (parameters["response_type"] != "code")
            return redirect(exchange, redirectUri, mapOf("error" to "unsupported_response_type", "state" to state))
        val challenge = parameters["code_challenge"]
        if (challenge.isNullOrEmpty() || parameters["code_challenge_method"] != "S256")
            return redirect(exchange, redirectUri, mapOf("error" to "invalid_request", "error_description" to "PKCE with S256 is required", "state" to state))
        if (!choose)
            return respond(exchange, 200, "text/html", page(parameters))
        val person = parameters["person"]?.toIntOrNull()?.let(people::getOrNull)
            ?: return respond(exchange, 400, "text/plain", "Unknown person")
        val code = code(Grant(redirectUri, challenge, parameters["nonce"], person, Instant.now().plus(codeLifetime)))
        redirect(exchange, redirectUri, mapOf("code" to code, "state" to state))
    }

    private fun isRedirectUri(uri: String): Boolean = try {
        val parsed = URI(uri)
        parsed.isAbsolute && (parsed.scheme == "https" || parsed.scheme == "http") && parsed.fragment == null
    } catch (_: Exception) {
        false
    }

    private fun page(parameters: Map<String, String>): String {
        fun links(group: List<Person>) = group.joinToString("\n") { person ->
            val href = "authorize/choose?" + encode(parameters + ("person" to people.indexOf(person).toString()))
            val subject = if (person in citizens) " (${html(person.subject)})" else ""
            """<li><a href="${html(href)}">${html(person.name)}</a>$subject</li>"""
        }
        return """
            <!DOCTYPE html>
            <html lang="en">
            <head><meta charset="utf-8"><title>eID stub</title></head>
            <body>
            <h1>eID stub</h1>
            <p>A stub: choose the fictional person to sign in as.</p>
            <h2>Doctors of the country of treatment</h2>
            <p>For the application of the country of treatment.</p>
            <ul>
            ${links(doctors)}
            </ul>
            <h2>Citizens of Norway</h2>
            <p>For the access log of the citizen portal, by their national identity numbers.</p>
            <ul>
            ${links(citizens)}
            </ul>
            </body>
            </html>
            """.trimIndent()
    }

    private fun token(exchange: HttpExchange) {
        if (exchange.requestMethod != "POST")
            return respond(exchange, 405, "text/plain", "Only POST is supported")
        if (!authenticated(exchange.requestHeaders.getFirst("Authorization")))
            return respond(exchange, 401, "application/json", error("invalid_client", "Client authentication failed"), mapOf("WWW-Authenticate" to "Basic realm=\"eid\""))
        val form = query(String(exchange.requestBody.readAllBytes(), UTF_8))
        if (form["grant_type"] != "authorization_code")
            return respond(exchange, 400, "application/json", error("unsupported_grant_type", "Only authorization_code is supported"))
        val grant = form["code"]?.let(::grant)
        val verifier = form["code_verifier"]
        if (grant == null || grant.expires.isBefore(Instant.now()) || grant.redirectUri != form["redirect_uri"] || verifier == null || challenge(verifier) != grant.challenge)
            return respond(exchange, 400, "application/json", error("invalid_grant", "The code is invalid or expired, or the PKCE verifier doesn't match"))
        val now = Instant.now()
        val claims = JWTClaimsSet.Builder()
            .issuer(issuer.toString())
            .subject(grant.person.subject)
            .audience(clientId)
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plus(tokenLifetime)))
            .apply { if (grant.person.email != null) claim("email", grant.person.email).claim("email_verified", true) }
            .claim("name", grant.person.name)
            .apply { if (grant.nonce != null) claim("nonce", grant.nonce) }
            .build()
        val idToken = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).type(JOSEObjectType.JWT).build(), claims)
        idToken.sign(RSASSASigner(key))
        json(exchange, 200, mapOf(
            "access_token" to secret(),
            "token_type" to "Bearer",
            "expires_in" to tokenLifetime.toSeconds(),
            "id_token" to idToken.serialize(),
        ), mapOf("Cache-Control" to "no-store"))
    }

    /// Whether the request is authenticated as the client by HTTP Basic, whose id and secret are form-encoded as
    /// RFC 6749 section 2.3.1 says
    private fun authenticated(authorization: String?): Boolean {
        if (authorization == null || !authorization.startsWith("Basic ", ignoreCase = true))
            return false
        val credentials = try {
            String(Base64.getDecoder().decode(authorization.substring(6).trim()), UTF_8).split(':', limit = 2)
                .map { URLDecoder.decode(it, UTF_8) }
        } catch (_: IllegalArgumentException) {
            return false
        }
        return credentials.size == 2 && credentials[0] == clientId &&
            MessageDigest.isEqual(credentials[1].toByteArray(UTF_8), clientSecret.toByteArray(UTF_8))
    }

    /// A code holding the grant, encrypted, which [grant] reads on any instance with the same client secret
    private fun code(grant: Grant): String {
        val claims = JWTClaimsSet.Builder()
            .subject(grant.person.subject)
            .claim("redirect_uri", grant.redirectUri)
            .claim("code_challenge", grant.challenge)
            .apply { if (grant.nonce != null) claim("nonce", grant.nonce) }
            .expirationTime(Date.from(grant.expires))
            .build()
        val code = EncryptedJWT(JWEHeader(JWEAlgorithm.DIR, EncryptionMethod.A256GCM), claims)
        code.encrypt(DirectEncrypter(codeKey))
        return code.serialize()
    }

    /// The grant a code of [code] holds, or null if it isn't one, as when it was made with another secret or changed
    private fun grant(code: String): Grant? = try {
        val jwt = EncryptedJWT.parse(code)
        if (jwt.header.algorithm != JWEAlgorithm.DIR || jwt.header.encryptionMethod != EncryptionMethod.A256GCM)
            return null
        jwt.decrypt(DirectDecrypter(codeKey))
        val claims = jwt.jwtClaimsSet
        val person = people.find { it.subject == claims.subject } ?: return null
        Grant(
            redirectUri = claims.getStringClaim("redirect_uri") ?: return null,
            challenge = claims.getStringClaim("code_challenge") ?: return null,
            nonce = claims.getStringClaim("nonce"),
            person = person,
            expires = claims.expirationTime?.toInstant() ?: return null,
        )
    } catch (_: ParseException) {
        null
    } catch (_: JOSEException) {
        null
    }

    private fun challenge(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8)))

    private fun secret(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun redirect(exchange: HttpExchange, redirectUri: String, parameters: Map<String, String?>) {
        val separator = if (redirectUri.contains('?')) "&" else "?"
        respond(exchange, 302, "text/plain", "", mapOf("Location" to redirectUri + separator + encode(parameters)))
    }

    private fun encode(parameters: Map<String, String?>): String =
        parameters.filterValues { it != null }.entries.joinToString("&") { (name, value) ->
            URLEncoder.encode(name, UTF_8) + "=" + URLEncoder.encode(value, UTF_8)
        }

    private fun html(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun error(error: String, description: String) =
        JSONObjectUtils.toJSONString(mapOf("error" to error, "error_description" to description))

    private fun json(exchange: HttpExchange, status: Int, body: Map<String, Any>, headers: Map<String, String> = emptyMap()) =
        respond(exchange, status, "application/json", JSONObjectUtils.toJSONString(body), headers)

    companion object {
        private val codeLifetime: Duration = Duration.ofSeconds(60)
        private val tokenLifetime: Duration = Duration.ofMinutes(5)

        /// A new private RSA key to sign the ID tokens with, with a random key id
        fun generateKey(): RSAKey = RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate()

        /// The key of the codes, an AES key of 256 bits derived from the client's secret, which is meant for
        /// authenticating the client and not for encrypting, by HMAC-SHA256 with a label of its own
        private fun codeKey(clientSecret: String): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(clientSecret.toByteArray(UTF_8), "HmacSHA256"))
            return mac.doFinal("ncpeh eID stub authorization codes".toByteArray(UTF_8))
        }
    }
}
