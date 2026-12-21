package com.github.thxmasj.ncpeh.sources

import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

class SourcesTest {

    companion object {
        private lateinit var server: HttpServer
        private val client: HttpClient = HttpClient.newHttpClient()

        @BeforeAll
        @JvmStatic
        fun setUp() {
            server = Sources.start(0, Sources.Config(recordDelay = Duration.ofMillis(300)))
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            server.stop(0)
        }
    }

    private val base get() = "http://localhost:${server.address.port}"

    private fun get(path: String): HttpResponse<String> =
        client.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString())

    private fun search(path: String, identifier: String) =
        get("$path?identifier=" + URLEncoder.encode("${Patients.IdentifierSystem}|$identifier", UTF_8))

    @Suppress("UNCHECKED_CAST")
    private fun resources(response: HttpResponse<String>): List<Map<String, Any>> {
        val bundle = JSONObjectUtils.parse(response.body())
        assertThat(bundle["resourceType"]).isEqualTo("Bundle")
        assertThat(bundle["type"]).isEqualTo("searchset")
        val entries = (bundle["entry"] as List<Map<String, Any>>?).orEmpty()
        assertThat((bundle["total"] as Number).toInt()).isEqualTo(entries.size)
        return entries.map { it["resource"] as Map<String, Any> }
    }

    @Test
    fun `the register identifies a known patient and finds no unknown one`() {
        val response = search("/register/Patient", Patients.Complete)
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/fhir+json")
        val patient = resources(response).single()
        assertThat(patient["resourceType"]).isEqualTo("Patient")
        assertThat(patient["gender"]).isEqualTo("female")
        assertThat(patient["birthDate"]).isEqualTo("1958-03-14")
        assertThat(patient).doesNotContainKey("extension")
        assertThat(resources(search("/register/Patient", "01019912345"))).isEmpty()
    }

    @Test
    fun `the register tells that a patient has opted out`() {
        val patient = resources(search("/register/Patient", Patients.OptedOut)).single()
        assertThat(patient["extension"].toString()).contains(Fhir.OptOutExtension).contains("valueBoolean=true")
    }

    @Test
    fun `an identifier which is missing, malformed or of another system is a bad request`() {
        assertThat(get("/register/Patient").statusCode()).isEqualTo(400)
        assertThat(get("/register/Patient?identifier=" + Patients.Complete).statusCode()).isEqualTo(400)
        assertThat(get("/record/critical-information?identifier=urn:oid:1.2.3%7C" + Patients.Complete).statusCode()).isEqualTo(400)
        val response = get("/medications/MedicationStatement?identifier=urn:oid:2.16.578.1.12.4.1.4.1%7C123")
        assertThat(response.statusCode()).isEqualTo(400)
        assertThat(JSONObjectUtils.parse(response.body())["resourceType"]).isEqualTo("OperationOutcome")
    }

    @Test
    fun `the health record has the allergies, alerts and problems of the patient`() {
        val resources = resources(search("/record/critical-information", Patients.Complete))
        assertThat(resources.map { it["resourceType"] }).containsExactly("AllergyIntolerance", "Flag", "Condition", "Condition", "Condition")
        assertThat(resources.first()).containsKey("patient")
        assertThat(resources.drop(1)).allSatisfy { assertThat(it).containsKey("subject") }
        assertThat(resources.filter { it["resourceType"] == "Condition" }.map { it["code"].toString() })
            .anySatisfy { assertThat(it).contains("urn:oid:2.16.578.1.12.4.1.1.7170").contains("T90") }
        val noKnown = resources(search("/record/critical-information", Patients.NoKnownAllergies))
        assertThat(noKnown.first()["code"].toString()).contains("716186003")
    }

    @Test
    fun `the problem of the invalid patient has no code`() {
        val condition = resources(search("/record/critical-information", Patients.Invalid)).single { it["resourceType"] == "Condition" }
        assertThat(condition).doesNotContainKey("code")
    }

    @Test
    fun `the health record of the slow patient answers late`() {
        val start = System.nanoTime()
        assertThat(resources(search("/record/critical-information", Patients.RecordSlow))).isNotEmpty()
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(300))
    }

    @Test
    fun `the medication list has the medications, and is unavailable for one patient`() {
        val medications = resources(search("/medications/MedicationStatement", Patients.Complete))
        assertThat(medications).hasSize(2).allSatisfy {
            assertThat(it["resourceType"]).isEqualTo("MedicationStatement")
            assertThat(it["status"]).isEqualTo("active")
        }
        assertThat(medications.first()["medicationCodeableConcept"].toString()).contains("http://www.whocc.no/atc").contains("A10BA02")
        val failed = search("/medications/MedicationStatement", Patients.MedicationsFail)
        assertThat(failed.statusCode()).isEqualTo(503)
        assertThat(JSONObjectUtils.parse(failed.body())["resourceType"]).isEqualTo("OperationOutcome")
    }

    @Test
    fun `health is ok`() {
        assertThat(get("/health").statusCode()).isEqualTo(200)
    }

    @Test
    fun `a doctor signs in with the eID by the authorization code flow with PKCE`() {
        val discovery = JSONObjectUtils.parse(get("/eid/.well-known/openid-configuration").body())
        val issuer = "$base/eid"
        assertThat(discovery["issuer"]).isEqualTo(issuer)
        assertThat(discovery["code_challenge_methods_supported"] as List<*>).containsExactly("S256")

        val verifier = "a-pkce-verifier-of-at-least-43-characters-0123456789"
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8)))
        val redirectUri = "http://localhost:8080/callback"
        val query = mapOf(
            "client_id" to "idp", "redirect_uri" to redirectUri, "response_type" to "code", "scope" to "openid email profile",
            "state" to "the-state", "nonce" to "the-nonce", "code_challenge" to challenge, "code_challenge_method" to "S256",
        ).entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, UTF_8) }
        val authorizeUrl = URI.create(discovery["authorization_endpoint"] as String + "?" + query)
        val page = client.send(HttpRequest.newBuilder(authorizeUrl).build(), HttpResponse.BodyHandlers.ofString())
        assertThat(page.statusCode()).isEqualTo(200)
        assertThat(page.body()).contains("Dr. Astrid Lindqvist").contains("authorize/choose?")

        val chosen = client.send(HttpRequest.newBuilder(URI.create("$base/eid/authorize/choose?$query&person=0")).build(), HttpResponse.BodyHandlers.ofString())
        assertThat(chosen.statusCode()).isEqualTo(302)
        val location = URI.create(chosen.headers().firstValue("Location").orElseThrow())
        assertThat(location.toString()).startsWith("$redirectUri?")
        val returned = query(location.rawQuery)
        assertThat(returned["state"]).isEqualTo("the-state")
        val code = returned["code"]!!

        val form = "grant_type=authorization_code&code=$code&redirect_uri=${URLEncoder.encode(redirectUri, UTF_8)}&code_verifier=$verifier"
        val tokenRequest = HttpRequest.newBuilder(URI.create(discovery["token_endpoint"] as String))
            .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("idp:A_local_eid_secret".toByteArray(UTF_8)))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val tokens = client.send(tokenRequest, HttpResponse.BodyHandlers.ofString())
        assertThat(tokens.statusCode()).isEqualTo(200)
        val idToken = SignedJWT.parse(JSONObjectUtils.parse(tokens.body())["id_token"] as String)
        val key = JWKSet.parse(get("/eid/jwks").body()).getKeyByKeyId(idToken.header.keyID) as RSAKey
        assertThat(idToken.verify(RSASSAVerifier(key))).isTrue()
        assertThat(idToken.jwtClaimsSet.issuer).isEqualTo(issuer)
        assertThat(idToken.jwtClaimsSet.audience).containsExactly("idp")
        assertThat(idToken.jwtClaimsSet.subject).isEqualTo("se-hcp-1001")
        assertThat(idToken.jwtClaimsSet.getStringClaim("nonce")).isEqualTo("the-nonce")
        assertThat(idToken.jwtClaimsSet.getStringClaim("name")).isEqualTo("Dr. Astrid Lindqvist")

        // A code is redeemed once
        val again = client.send(tokenRequest, HttpResponse.BodyHandlers.ofString())
        assertThat(again.statusCode()).isEqualTo(400)
        assertThat(again.body()).contains("invalid_grant")
    }

    @Test
    fun `a citizen signs in with the eID, with their national identity number as the subject`() {
        val verifier = "a-pkce-verifier-of-at-least-43-characters-0123456789"
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8)))
        val redirectUri = "http://localhost:8080/callback"
        val query = mapOf(
            "client_id" to "idp", "redirect_uri" to redirectUri, "response_type" to "code", "scope" to "openid profile",
            "state" to "s", "code_challenge" to challenge, "code_challenge_method" to "S256",
        ).entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, UTF_8) }
        val page = get("/eid/authorize?$query").body()
        assertThat(page).contains("Citizens of Norway").contains("Ingrid Haugen</a> (${Patients.Complete})")
        val href = Regex("href=\"([^\"]*)\">Ingrid Haugen<").find(page)!!.groupValues[1].replace("&amp;", "&")

        val chosen = get("/eid/$href")
        assertThat(chosen.statusCode()).isEqualTo(302)
        val code = query(URI.create(chosen.headers().firstValue("Location").orElseThrow()).rawQuery)["code"]!!
        val tokens = client.send(
            HttpRequest.newBuilder(URI.create("$base/eid/token"))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("idp:A_local_eid_secret".toByteArray(UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=authorization_code&code=$code&redirect_uri=${URLEncoder.encode(redirectUri, UTF_8)}&code_verifier=$verifier"))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertThat(tokens.statusCode()).isEqualTo(200)
        val claims = SignedJWT.parse(JSONObjectUtils.parse(tokens.body())["id_token"] as String).jwtClaimsSet
        assertThat(claims.subject).isEqualTo(Patients.Complete)
        assertThat(claims.getStringClaim("name")).isEqualTo("Ingrid Haugen")
        assertThat(claims.getClaim("email")).isNull()
    }

    @Test
    fun `the eID refuses a wrong secret, a sign-in without PKCE and an unknown client`() {
        val wrongSecret = client.send(
            HttpRequest.newBuilder(URI.create("$base/eid/token"))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("idp:wrong".toByteArray(UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=authorization_code&code=x"))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertThat(wrongSecret.statusCode()).isEqualTo(401)
        val withoutPkce = get("/eid/authorize?client_id=idp&redirect_uri=http%3A%2F%2Flocalhost%2Fcb&response_type=code&state=s")
        assertThat(withoutPkce.statusCode()).isEqualTo(302)
        assertThat(withoutPkce.headers().firstValue("Location").orElseThrow()).contains("error=invalid_request").contains("state=s")
        assertThat(get("/eid/authorize?client_id=other&redirect_uri=http%3A%2F%2Flocalhost%2Fcb&response_type=code").statusCode()).isEqualTo(400)
    }
}
