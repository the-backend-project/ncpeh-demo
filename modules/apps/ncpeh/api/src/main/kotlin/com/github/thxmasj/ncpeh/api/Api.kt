package com.github.thxmasj.ncpeh.api

import com.github.thxmasj.backend.core.Validated
import com.github.thxmasj.backend.core.Validated.invalid
import com.github.thxmasj.backend.core.Validated.valid
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpRequest
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.inbox.AccessToken
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier
import com.github.thxmasj.backend.http.inbox.DPoPProofs
import com.github.thxmasj.backend.http.inbox.Form
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest
import com.github.thxmasj.backend.http.inbox.PresentedToken
import com.github.thxmasj.ncpeh.NotAnswered
import com.github.thxmasj.ncpeh.PatientSummaries
import com.github.thxmasj.ncpeh.Professional
import com.github.thxmasj.ncpeh.SummaryRequest
import com.nimbusds.jwt.SignedJWT
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Optional
import java.util.UUID

/// The FHIR API of the contact point: `GET /Patient/$summary?identifier=…`, the operation of the International Patient
/// Summary, which the contact points of the countries of treatment call with an access token of the identity provider,
/// bound to their key by DPoP, and the country of treatment in the token.
///
/// | Request                              | Response                                                                   |
/// |--------------------------------------|----------------------------------------------------------------------------|
/// | `GET /Patient/$summary?identifier=…` | `200 OK` with the summary, a `Bundle` of type `document`, or an `OperationOutcome` with 403, 404, 500 or 503 |
/// | `GET /metadata`                      | `200 OK` with the `CapabilityStatement`, without a token                  |
///
/// The health professional and the purpose of use come in headers, which the contact point of the country of treatment
/// vouches for, as it does for the attributes of the SAML assertions of MyHealth@EU (see the README). A request is
/// deduplicated on its `X-Request-Id`: a request sent again, e.g. after a timeout, gets the answer of the first,
/// without the summary being disclosed again.
object Api {

  const val SCOPE = "patient-summary"

  /// The claim of the access tokens of the contact points with their country, an ISO 3166-1 alpha-2 code, which the
  /// identity provider gives the tokens of a client registered with it
  const val COUNTRY_CLAIM = "country"

  private val identifier = Regex("${Regex.escape(PatientSummaries.IDENTIFIER_SYSTEM)}\\|([0-9]{11})")

  /// What the request itself says: the patient, the health professional and the purpose
  @JvmRecord
  data class Query(val identifier: String, val professional: Professional, val purpose: String)

  fun inbox(summaries: PatientSummaries, verifier: AccessTokenVerifier, proofs: DPoPProofs): HttpInbox =
    HttpInbox.of(listOf(summary(summaries, verifier, proofs)))

  private fun summary(summaries: PatientSummaries, verifier: AccessTokenVerifier, proofs: DPoPProofs): HttpInboxRequest<Query> =
    HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/Patient/\$summary" }
      .contentParser(::query)
      .deduplicateOn { r, _ -> r.headers().firstValue("X-Request-Id").map { valid(it) }.orElseGet { invalid("No X-Request-Id") } }
      .authorizer(HttpInbox.dpopToken(verifier::verify, proofs, null, ::client, SCOPE))
      .process(
        PatientSummaries.SummaryRequested,
        summaries.entityType,
        { r -> SummaryRequest(r.body().identifier, country(r.message())!!, r.authorizedSubject(), r.body().professional, r.body().purpose) },
        HttpInboxRequest.newEntity(),
      )
      .response(PatientSummaries.SummaryAnswered) { c ->
        HttpResponse(200, "OK", Headers.of("Content-Type", FHIR_JSON, "X-Correlation-Id", c.correlationId()), c.input().toByteArray(UTF_8))
      }
      .response(PatientSummaries.SummaryNotAnswered) { c -> outcome(c.input(), c.correlationId()) }
      .build("Patient summary", UUID.fromString("6f3b2a91-5c47-4e8d-9a16-0b7e4d2c8f53"))

  /// The client of a token, the contact point of a country of treatment, which must have its country
  private fun client(token: String, verified: AccessToken): Optional<String> =
    if (countryOf(token) != null) Optional.of(verified.clientId()) else Optional.empty()

  /// The country of the token of a request, which the authorizer has verified
  private fun country(request: HttpRequest<ByteArray>): String? =
    PresentedToken.of(request).map { countryOf(it.token()) }.orElse(null)

  private fun countryOf(token: String): String? =
    runCatching { SignedJWT.parse(token).jwtClaimsSet.getStringClaim(COUNTRY_CLAIM) }.getOrNull()
      ?.takeIf { it.matches(Regex("[A-Z]{2}")) }

  /// The query of the request: the patient's Norwegian identifier, as a token of the system of national identity
  /// numbers, and the headers with the health professional and the purpose of use
  private fun query(request: HttpRequest<ByteArray>): Validated<Query> {
    val parameters = Form.parse(request.uri().rawQuery ?: "")
    val patient = parameters["identifier"]?.let { identifier.matchEntire(it) }?.groupValues?.get(1)
      ?: return invalid("The identifier must be ${PatientSummaries.IDENTIFIER_SYSTEM}|<11 digits>")
    val headers = request.headers()
    fun header(name: String): String? = headers.firstValue(name).orElse(null)?.takeIf { it.isNotBlank() }
    val id = header("X-Professional-Id") ?: return invalid("No X-Professional-Id")
    val name = header("X-Professional-Name") ?: return invalid("No X-Professional-Name")
    val role = header("X-Professional-Role") ?: return invalid("No X-Professional-Role")
    val purpose = header("X-Purpose-Of-Use") ?: return invalid("No X-Purpose-Of-Use")
    return valid(Query(patient, Professional(id, name, role, header("X-Professional-Organisation")), purpose))
  }

  private const val FHIR_JSON = "application/fhir+json;charset=UTF-8"

  private fun outcome(notAnswered: NotAnswered, correlationId: String): HttpResponse<ByteArray> {
    val body = mapOf(
      "resourceType" to "OperationOutcome",
      "issue" to listOf(mapOf("severity" to "error", "code" to notAnswered.code, "diagnostics" to notAnswered.text)),
    )
    return HttpResponse(
      notAnswered.status,
      reason(notAnswered.status),
      Headers.of("Content-Type", FHIR_JSON, "X-Correlation-Id", correlationId),
      com.github.thxmasj.backend.core.DataType.objectMapper.writeValueAsString(body).toByteArray(UTF_8),
    )
  }

  private fun reason(status: Int) = when (status) {
    403 -> "Forbidden"
    404 -> "Not Found"
    503 -> "Service Unavailable"
    else -> "Internal Server Error"
  }

  /// What the API does, for `GET /metadata`, which FHIR clients ask before anything else
  internal val capabilityStatement: ByteArray = """
    {
      "resourceType": "CapabilityStatement",
      "status": "active",
      "date": "2026-12-14",
      "publisher": "The backend project",
      "kind": "instance",
      "implementation": {"description": "National Contact Point for eHealth, Norway (demo)"},
      "fhirVersion": "4.0.1",
      "format": ["application/fhir+json"],
      "implementationGuide": ["http://hl7.eu/fhir/eps/ImplementationGuide/hl7.fhir.eu.eps"],
      "rest": [{
        "mode": "server",
        "security": {
          "description": "An access token of the identity provider, bound to the key of the client by DPoP (RFC 9449), with the scope $SCOPE and the claim $COUNTRY_CLAIM, and the headers X-Request-Id, X-Professional-Id, X-Professional-Name, X-Professional-Role and X-Purpose-Of-Use"
        },
        "resource": [{
          "type": "Patient",
          "operation": [{"name": "summary", "definition": "http://hl7.org/fhir/uv/ips/OperationDefinition/summary"}]
        }]
      }]
    }
  """.trimIndent().toByteArray(UTF_8)
}
