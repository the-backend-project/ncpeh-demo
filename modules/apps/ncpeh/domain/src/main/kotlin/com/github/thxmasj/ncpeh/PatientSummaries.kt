package com.github.thxmasj.ncpeh

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession
import com.github.thxmasj.backend.core.EntitySelector.newEntityId
import com.github.thxmasj.backend.core.EntityType
import com.github.thxmasj.backend.core.EntityType.Begin
import com.github.thxmasj.backend.core.EventLog
import com.github.thxmasj.backend.core.EventType
import com.github.thxmasj.backend.core.Severity
import com.github.thxmasj.backend.core.State
import com.github.thxmasj.backend.core.TransitionModel
import com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent
import com.github.thxmasj.backend.core.Tuples.tuple
import com.github.thxmasj.backend.core.Validated
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpRequest
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.Masking
import com.github.thxmasj.backend.http.inbox.HttpInbox.Request
import com.github.thxmasj.backend.http.inbox.ResponseEventType
import com.github.thxmasj.backend.http.outbox.HttpClient
import com.github.thxmasj.backend.http.outbox.HttpOutbox
import com.github.thxmasj.backend.transport.kafka.KafkaRecord
import com.github.thxmasj.backend.transport.kafka.outbox.KafkaOutbox
import com.github.thxmasj.backend.transport.kafka.outbox.KafkaOutboxProducer
import com.github.thxmasj.backend.transport.outbox.AtLeastOnce
import com.github.thxmasj.backend.transport.outbox.AtMostOnceDispatcher
import com.github.thxmasj.backend.transport.outbox.DispatchContext
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.hl7.fhir.r4.model.BooleanType
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.Patient

/// The requests for Patient Summaries, an entity type, `Patient summary request`, with an entity for each request a
/// health professional in another country makes for the summary of a Norwegian patient. Its event log is the audit
/// trail of the disclosure: who asked, from which country and for what purpose, what was disclosed, and which
/// national services were unavailable.
///
/// ```
/// Begin --Identification requested--> Identifying --Sources asked--> Collecting --Summary disclosed--> Disclosed
///       --Summary request refused--> Refused       --Patient not identified--> Refused
///                                                  --Summary request refused--> Refused, if the patient opted out
///                                                  --Identification failed--> Failed
///                                                                             --Source answered--> Collecting
///                                                                             --Source unavailable--> Collecting
///                                                                             --Partial summary disclosed--> Disclosed
///                                                                             --Summary invalid--> Failed
/// ```
///
/// A request is checked against the [Policy] before anything is looked up. The patient is then identified by the
/// population register, and the summary collected from the core health record and the medication list, each by an
/// at-most-once outbox request with a short timeout, as a doctor is waiting. A national service which fails doesn't
/// fail the summary: its sections say that the information is unavailable. Once both have settled, in whichever
/// session comes last, the summary is assembled, validated and disclosed: the request, which waits for its answer
/// meanwhile, is answered with it, and the disclosure is published to Kafka, or delivered to the citizen portal over
/// HTTP, as the [Publication] says. Delivered over HTTP, the request is told when the portal has taken it:
///
/// ```
/// Disclosed --Disclosure delivered--> Disclosed
/// ```
///
/// The replies of the national services are kept in the events of the request, which the summary is assembled from,
/// and masked in those of the outbox requests, which would only repeat them.
class PatientSummaries(
  services: NationalServices,
  private val validator: SummaryValidator?,
  private val publication: Publication,
) {

  /// The national services and the HTTP client they are asked with
  ///
  /// @param timeout how long a national service may take to answer, after which it is unavailable
  @JvmRecord
  data class NationalServices(
    val register: URI,
    val record: URI,
    val medications: URI,
    val timeout: Duration,
    val client: HttpClient?,
  )

  /// How disclosures reach the citizen portal, both at least once, with the id of the request as their message id
  sealed interface Publication {

    /// Published to a topic of Kafka, which the portal consumes
    @JvmRecord
    data class Kafka(val producer: KafkaOutboxProducer, val topic: String) : Publication

    /// Delivered to the portal by `PUT {portal}/disclosures/{request}`, with the HTTP client, which authenticates to it
    ///
    /// @param portal the URL of the portal
    @JvmRecord
    data class Http(val portal: URI, val client: HttpClient?) : Publication
  }

  /// The states of a request, whose names Kotlin enums can't give [State], as their `name` is a property
  object States {
    val Identifying: State = State.of("Identifying")
    val Collecting: State = State.of("Collecting")
    val Disclosed: State = State.of("Disclosed")
    val Refused: State = State.of("Refused")
    val Failed: State = State.of("Failed")
  }

  val entityType: EntityType = EntityType.of("Patient summary request", ID) { transitions() }

  private val register: AtMostOnceDispatcher<String, HttpRequest<Void>>
  private val record: AtMostOnceDispatcher<String, HttpRequest<Void>>
  private val medications: AtMostOnceDispatcher<String, HttpRequest<Void>>
  private val publications: AtLeastOnce<KafkaRecord<DisclosureNotice>>?
  private val deliveries: AtLeastOnce<HttpRequest<DisclosureNotice>>?

  init {
    val registerRequest = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.string())
      .forwarder(services.client)
      .inflightTimeout(services.timeout)
      .processType(entityType)
      .onNotSent(IdentificationFailed) { _ -> "The population register was not asked in time" }
      .onMissingResponse(IdentificationFailed) { _ -> "The population register didn't answer in time" }
      .onInvalidResponseRejection(IdentificationFailed) { d -> "The population register answered with what isn't a Bundle: ${d.t2()}" }
      .onInvalidResponseUnknown(IdentificationFailed) { d -> "The population register answered with what isn't a Bundle: ${d.t2()}" }
      .contentParser(::body)
      .onSuccess(RegisterAnswered) { r -> r.body() }
      .onFailure(IdentificationFailed) { r -> "The population register answered with status ${r.statusCode()}" }
      .onValidResponseUnknown(IdentificationFailed) { r -> "The population register answered with status ${r.statusCode()}" }
      .isAccepted { r -> r.statusCode() == 200 }
      .isRejected { r -> r.statusCode() != 200 }
      .isRejectedByInvalidResponse { d -> d.t1().statusCode() != 200 }
      .masking(Masking.responseBody())
      .build("Population register lookup", UUID.fromString("a7941d4d-5f10-4f38-bc05-ddad2bf52e9e"))
    register = AtMostOnceDispatcher.of(registerRequest) { identifier: String ->
      get(services.register, "Patient", identifier)
    }
    record = AtMostOnceDispatcher.of(source(services, Source.HealthRecord, UUID.fromString("813f8164-4345-4e9e-9357-a221c16a2769"))) { identifier: String ->
      get(services.record, "critical-information", identifier)
    }
    medications = AtMostOnceDispatcher.of(source(services, Source.MedicationList, UUID.fromString("54843df2-f46e-4657-92bb-bdf95987bf79"))) { identifier: String ->
      get(services.medications, "MedicationStatement", identifier)
    }
    publications = (publication as? Publication.Kafka)?.let { kafka ->
      KafkaOutbox.atLeastOnce(DataType.json(DisclosureNotice::class.java))
        .producer(kafka.producer)
        .isAttemptAvailable(::isAttemptAvailable)
        .backoffAlgorithm(::backoff)
        .build("Disclosure publication", UUID.fromString("c5930a51-17b6-47cf-8d87-bbd7c0b6ae14"))
    }
    // A response of 5xx, or a token the portal doesn't take yet, e.g. before it has fetched the identity provider's
    // keys, may be answered otherwise next time, while the portal takes a request sent again as the first one
    deliveries = (publication as? Publication.Http)?.let { http ->
      HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.json(DisclosureNotice::class.java))
        .responsePayloadType(DataType.none())
        .forwarder(http.client)
        .inflightTimeout(Duration.ofSeconds(30))
        .processType(entityType)
        .contentParser { _ -> Validated.valid(null) }
        .onSuccess(DisclosureDelivered)
        .isAccepted { r -> r.statusCode() in 200..299 }
        .isFailureTransient { r -> r.statusCode() >= 500 || r.statusCode() == 401 || r.statusCode() == 429 }
        .isRejectedByInvalidResponse { d -> d.t1().statusCode() !in 200..299 }
        .isFailureByInvalidResponseTransient { d -> d.t1().statusCode() >= 500 }
        .isAttemptAvailable(::isAttemptAvailable)
        .backoffAlgorithm(::backoff)
        .build("Disclosure delivery", UUID.fromString("0d6f4f9e-3a51-4d0b-9a4b-2f7c1e8d5b36"))
    }
  }

  /// The outbox request asking a national service of the summary, whose outcome is told the request by
  /// [SourceReplied], whatever it is
  private fun source(services: NationalServices, source: Source, id: UUID) = HttpOutbox.atMostOnce()
    .requestPayloadType(DataType.none())
    .responsePayloadType(DataType.string())
    .forwarder(services.client)
    .inflightTimeout(services.timeout)
    .processType(entityType)
    .onNotSent(SourceReplied) { _ -> SourceReply(source, null, "Not asked in time") }
    .onMissingResponse(SourceReplied) { _ -> SourceReply(source, null, "No answer in time") }
    .onInvalidResponseRejection(SourceReplied) { d -> SourceReply(source, null, "Not a Bundle: ${d.t2()}") }
    .onInvalidResponseUnknown(SourceReplied) { d -> SourceReply(source, null, "Not a Bundle: ${d.t2()}") }
    .contentParser(::body)
    .onSuccess(SourceReplied) { r -> SourceReply(source, r.body(), null) }
    .onFailure(SourceReplied) { r -> SourceReply(source, null, "Status ${r.statusCode()}") }
    .onValidResponseUnknown(SourceReplied) { r -> SourceReply(source, null, "Status ${r.statusCode()}") }
    .isAccepted { r -> r.statusCode() == 200 }
    .isRejected { r -> r.statusCode() != 200 }
    .isRejectedByInvalidResponse { d -> d.t1().statusCode() != 200 }
    .masking(Masking.responseBody())
    .build(source.lookup, id)

  private fun transitions(): Map<State, List<TransitionModel<*, *>>> {
    val refused = refused()
    val sourceAnswered = settled(SourceAnswered)
    val sourceUnavailable = settled(SourceUnavailable)
    val disclosed = disclosed(SummaryDisclosed)
    val partiallyDisclosed = disclosed(PartialSummaryDisclosed)
    val invalid = invalid()
    return mapOf(
      Begin to listOf(
        onEvent(SummaryRequested).to(States.Identifying)
          .assembleInput()
          .`when` { Policy.refusal(it) != null }.then(refused) { Refusal(Policy.refusal(it)!!, it) }
          .otherwise(identificationRequested()) { it },
      ),
      States.Identifying to listOf(
        onEvent(RegisterAnswered).to(States.Identifying)
          .assembleInput()
          .map { identified(it) }
          .`when` { it == null }.then(notIdentified()) { _ -> null }
          .`when` { optedOut(it!!) }.then(refused) { _ -> Refusal("The patient has not consented to sharing their Patient Summary across borders", null) }
          .otherwise(sourcesAsked()) { it!! },
        onEvent(IdentificationFailed).to(States.Failed).severity(Severity.Warning)
          .assembleInput()
          .trigger(SummaryNotAnswered).with { NotAnswered(503, "transient", "The patient could not be identified, as the population register is unavailable") }
          .on(Request).identifiedBy(entityIdFromSession())
          .output { d -> d.t1() },
      ),
      States.Collecting to listOf(
        onEvent(SourceReplied).to(States.Collecting)
          .assemble { c -> collected(c.log(), c.input(), c.timestamp(), c.log().entityId()) }
          .`when` { it.assembled == null && it.reply.failure == null }.then(sourceAnswered) { it.reply }
          .`when` { it.assembled == null }.then(sourceUnavailable) { it.reply }
          .`when` { it.errors.isNotEmpty() }.then(invalid) { it }
          .`when` { it.unavailable.isNotEmpty() }.then(partiallyDisclosed) { it }
          .otherwise(disclosed) { it },
      ),
      States.Disclosed to listOfNotNull(deliveries?.let { delivered() }),
      States.Refused to listOf(),
      States.Failed to listOf(),
    )
  }

  /// The request, allowed by the policy, which the population register is asked to identify the patient of
  private fun identificationRequested(): TransitionModel<SummaryRequest, SummaryRequest> =
    onEvent(IdentificationRequested).to(States.Identifying)
      .assemble { c -> tuple(c.input(), DispatchContext.of(c)) }
      .trigger(register.requestDispatched()).withReactive { d -> register.input(d.t2(), d.t1().identifier) }
      .on(register.outbox()).identifiedBy(newEntityId())
      .output { d -> d.t1().t1() }

  /// A request which may not be answered, before or after the patient is looked up, answered with 403 Forbidden
  private fun refused(): TransitionModel<Refusal, Refusal> =
    onEvent(RequestRefused).to(States.Refused).severity(Severity.Warning)
      .assembleInput()
      .trigger(SummaryNotAnswered).with { NotAnswered(403, "forbidden", it.reason) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output { d -> d.t1() }

  private fun notIdentified(): TransitionModel<Void, Void> =
    onEvent(PatientNotIdentified).to(States.Refused).severity(Severity.Warning)
      .trigger(SummaryNotAnswered).with { NotAnswered(404, "not-found", "No patient has the identifier") }
      .on(Request).identifiedBy(entityIdFromSession())
      .output()

  /// The patient identified, whose summary the national services are asked for
  private fun sourcesAsked(): TransitionModel<String, String> =
    onEvent(SourcesAsked).to(States.Collecting)
      .assemble { c -> tuple(c.input(), DispatchContext.of(c), c.log().one(IdentificationRequested).identifier) }
      .trigger(record.requestDispatched()).withReactive { d -> record.input(d.t2(), d.t3()) }
      .on(record.outbox()).identifiedBy(newEntityId())
      .trigger(medications.requestDispatched()).withReactive { d -> medications.input(d.t1().t2(), d.t1().t3()) }
      .on(medications.outbox()).identifiedBy(newEntityId())
      .output { d -> d.t1().t1().t1() }

  /// A national service settled while the other is still being asked
  private fun settled(eventType: EventType<SourceReply, SourceReply>): TransitionModel<SourceReply, SourceReply> =
    onEvent(eventType).toSelf()
      .severity(if (eventType == SourceUnavailable) Severity.Warning else Severity.Info)
      .assembleInput()
      .output { it }

  /// The summary disclosed, whole or with sections whose national service was unavailable: the request is answered
  /// with it, and the disclosure published or delivered
  private fun disclosed(eventType: EventType<Collected, Disclosure>): TransitionModel<Collected, Disclosure> {
    val answered = onEvent(eventType).to(States.Disclosed)
      .severity(if (eventType == PartialSummaryDisclosed) Severity.Warning else Severity.Info)
      .assemble { c -> tuple(c.input(), notice(c.log().one(IdentificationRequested), c.log().entityId(), c.timestamp(), c.input()), DispatchContext.of(c)) }
      .trigger(SummaryAnswered).with { d -> d.t1().assembled!!.json }
      .on(Request).identifiedBy(entityIdFromSession())
    return when (val p = publication) {
      is Publication.Kafka -> answered
        .trigger(publications!!.requestDispatched()).with { d -> byPatient(KafkaOutbox.record(p.topic, d.t1().t3(), d.t1().t2())) }
        .on(publications).identifiedBy(newEntityId())
        .output { d -> d.t1().t1().t1().let { Disclosure(it.reply, it.document, it.assembled!!.sections, it.unavailable) } }
      is Publication.Http -> answered
        .trigger(deliveries!!.requestDispatched()).with { d -> put(p.portal, d.t1().t2()) }
        .on(deliveries).identifiedBy(newEntityId())
        .output { d -> d.t1().t1().t1().let { Disclosure(it.reply, it.document, it.assembled!!.sections, it.unavailable) } }
    }
  }

  /// The portal has taken the disclosure delivered to it
  private fun delivered(): TransitionModel<Void, Void> =
    onEvent(DisclosureDelivered).toSelf().output()

  /// A summary which isn't valid against the profiles, which is not disclosed, but answered with 500 and the errors
  private fun invalid(): TransitionModel<Collected, Invalidity> =
    onEvent(SummaryInvalid).to(States.Failed).severity(Severity.Warning)
      .assemble { c -> Invalidity(c.input().reply, c.input().errors) }
      .trigger(SummaryNotAnswered).with { NotAnswered(500, "processing", "The summary assembled is not valid, and is not disclosed") }
      .on(Request).identifiedBy(entityIdFromSession())
      .output { d -> d.t1() }

  /// The replies of the national services so far, with the one just received, and, if it was the last, the summary
  /// assembled of them and its errors
  @JvmRecord
  internal data class Collected(
    val reply: SourceReply,
    val document: UUID,
    val assembled: Assembler.Assembled?,
    val errors: List<String>,
    val unavailable: List<Source>,
  )

  private fun collected(log: EventLog, reply: SourceReply, timestamp: ZonedDateTime, id: UUID): Collected {
    val replies = (log.all(SourceAnswered) + log.all(SourceUnavailable) + reply).associateBy { it.source }
    val unavailable = replies.values.filter { it.failure != null }.map { it.source }.sorted()
    if (replies.size < Source.entries.size)
      return Collected(reply, id, null, emptyList(), unavailable)
    val assembled = Assembler.assemble(id, timestamp, log.one(SourcesAsked), replies)
    return Collected(reply, id, assembled, validator?.errors(assembled.json) ?: emptyList(), unavailable)
  }

  companion object {

    val ID: UUID = UUID.fromString("dfe77e0a-f764-4243-9dfa-820b5a9a0c1b")

    /// The system of Norwegian national identity numbers and D numbers
    const val IDENTIFIER_SYSTEM = "urn:oid:2.16.578.1.12.4.1.4.1"

    /// The extension of the Patient of the population register saying the patient has opted out of sharing their
    /// summary across borders
    const val OPT_OUT_EXTENSION = "https://github.com/the-backend-project/ncpeh-demo/fhir/StructureDefinition/cross-border-opt-out"

    /// A summary asked for, which is never stored, as the request is either refused or the patient identified
    @JvmField
    val SummaryRequested: EventType<SummaryRequest, Void> = EventType.of(
      "Summary requested",
      UUID.fromString("9c4e7f1c-67ee-4f69-ac6e-0eb2d79f6585"),
      DataType.json(SummaryRequest::class.java),
      DataType.none(),
    )
    internal val IdentificationRequested: EventType<SummaryRequest, SummaryRequest> = EventType.of(
      "Identification requested",
      UUID.fromString("dc521527-a5cb-4866-9d07-7cd67cd8df33"),
      DataType.json(SummaryRequest::class.java),
    )
    internal val RequestRefused: EventType<Refusal, Refusal> = EventType.of(
      "Summary request refused",
      UUID.fromString("3665c9dd-aac0-4d00-a462-8d535fa2792c"),
      DataType.json(Refusal::class.java),
    )
    /// The answer of the population register, which is never stored, as the patient is either identified or not
    private val RegisterAnswered: EventType<String, Void> = EventType.of(
      "Population register answered",
      UUID.fromString("99d90c5a-9a57-4a52-97ed-98c0c0aa733e"),
      DataType.string(),
      DataType.none(),
    )
    internal val PatientNotIdentified: EventType<Void, Void> = EventType.of(
      "Patient not identified",
      UUID.fromString("b380d839-7f75-4d59-ac53-638db27c4778"),
    )
    internal val IdentificationFailed: EventType<String, String> = EventType.of(
      "Identification failed",
      UUID.fromString("ed6d409b-e3e8-4405-8ac5-e3e1b5af1ddc"),
      DataType.string(),
    )
    /// The patient identified, whose Patient of the population register is stored, as the summary is assembled of it
    internal val SourcesAsked: EventType<String, String> = EventType.of(
      "Sources asked",
      UUID.fromString("a556af4e-c07f-4304-a11a-78bf7048e0af"),
      DataType.string(),
    )
    /// The outcome of a national service, which is never stored, as it is one of the events below
    private val SourceReplied: EventType<SourceReply, Void> = EventType.of(
      "Source replied",
      UUID.fromString("7b44c93a-6e9f-43dd-8a00-eb1b0efe427c"),
      DataType.json(SourceReply::class.java),
      DataType.none(),
    )
    internal val SourceAnswered: EventType<SourceReply, SourceReply> = EventType.of(
      "Source answered",
      UUID.fromString("9a27c8d3-b3b4-429a-86b0-cf04146e1823"),
      DataType.json(SourceReply::class.java),
    )
    internal val SourceUnavailable: EventType<SourceReply, SourceReply> = EventType.of(
      "Source unavailable",
      UUID.fromString("283af578-08bf-42e2-a88f-dba2d7ba5833"),
      DataType.json(SourceReply::class.java),
    )
    internal val SummaryDisclosed: EventType<Collected, Disclosure> = EventType.of(
      "Summary disclosed",
      UUID.fromString("180c5af9-f339-467d-ba02-ffa1a7dac250"),
      DataType.json(Collected::class.java),
      DataType.json(Disclosure::class.java),
    )
    /// A summary disclosed although a national service was unavailable, of severity `Warning`, so that monitoring
    /// tells summaries lacking information apart, also when the national service which was unavailable settled last
    internal val PartialSummaryDisclosed: EventType<Collected, Disclosure> = EventType.of(
      "Partial summary disclosed",
      UUID.fromString("afda4d2a-0640-4289-94c4-7dcd09302631"),
      DataType.json(Collected::class.java),
      DataType.json(Disclosure::class.java),
    )
    /// The disclosure delivered to the portal over HTTP, which it has taken
    internal val DisclosureDelivered: EventType<Void, Void> = EventType.of(
      "Disclosure delivered",
      UUID.fromString("e2b8a3c4-7d19-4f0e-8c6a-5b1d9e3f7a20"),
    )
    internal val SummaryInvalid: EventType<Collected, Invalidity> = EventType.of(
      "Summary invalid",
      UUID.fromString("cc99e0a8-2df8-4885-a896-c6153e361484"),
      DataType.json(Collected::class.java),
      DataType.json(Invalidity::class.java),
    )

    /// The answer to the request: the summary, a FHIR Bundle of type `document` in JSON
    @JvmField
    val SummaryAnswered = ResponseEventType(
      "Summary answered",
      UUID.fromString("63e54da3-ad1c-4059-ae39-5482ad36c5db"),
      DataType.string(),
    )

    /// The answer to a request which isn't answered with a summary
    @JvmField
    val SummaryNotAnswered = ResponseEventType(
      "Summary not answered",
      UUID.fromString("6671a661-477c-4e13-82d4-2c099a8f9c85"),
      DataType.json(NotAnswered::class.java),
    )

    private val fhir = ca.uhn.fhir.context.FhirContext.forR4Cached()

    private fun get(base: URI, path: String, identifier: String): HttpRequest<Void> = HttpRequest.create(
      Method.GET,
      URI.create("${base.toString().trimEnd('/')}/$path?identifier=" + URLEncoder.encode("$IDENTIFIER_SYSTEM|$identifier", UTF_8)),
      Headers.of("Accept", "application/fhir+json"),
    )

    private fun body(response: HttpResponse<ByteArray>): Validated<String> {
      if (response.statusCode() != 200)
        return Validated.valid(response.body()?.toString(UTF_8) ?: "")
      val body = response.body()?.toString(UTF_8) ?: return Validated.invalid("No body")
      return try {
        fhir.newJsonParser().parseResource(Bundle::class.java, body)
        Validated.valid(body)
      } catch (e: Exception) {
        Validated.invalid(e.message ?: e.toString())
      }
    }

    /// The Patient of the population register's answer, as JSON, or null if it has none, or more than one
    private fun identified(answer: String): String? {
      val patients = fhir.newJsonParser().parseResource(Bundle::class.java, answer).entry
        .mapNotNull { it.resource as? Patient }
      return if (patients.size == 1) fhir.newJsonParser().encodeResourceToString(patients.single()) else null
    }

    private fun optedOut(patient: String): Boolean =
      fhir.newJsonParser().parseResource(Patient::class.java, patient).getExtensionByUrl(OPT_OUT_EXTENSION)
        ?.value.let { it is BooleanType && it.booleanValue() }

    private fun isAttemptAvailable(retry: AtLeastOnce.RetryContext) = retry.now().isBefore(retry.enqueueTime().plusDays(1))

    private fun backoff(retry: AtLeastOnce.RetryContext): Duration =
      Duration.ofSeconds(minOf(300L, 1L shl minOf(retry.attemptNumber(), 8L).toInt()))

    /// The delivery of a disclosure to the portal, by its request's id, which the portal deduplicates it on
    private fun put(portal: URI, notice: DisclosureNotice): HttpRequest<DisclosureNotice> =
      HttpRequest.create(
        Method.PUT,
        URI.create("${portal.toString().trimEnd('/')}/disclosures/${notice.request}"),
        Headers.of("Content-Type", "application/json"),
        notice,
      )

    /// The record of a disclosure, with the patient as its key rather than the request, so that the disclosures of a
    /// patient are on the same partition, and a consumer gets them in order
    private fun byPatient(record: KafkaRecord<DisclosureNotice>) =
      KafkaRecord(record.topic(), null, null, null, record.value().patient.toByteArray(UTF_8), record.headers(), record.value())

    private fun notice(request: SummaryRequest, id: UUID, timestamp: ZonedDateTime, collected: Collected) = DisclosureNotice(
      id,
      request.identifier,
      DateTimeFormatter.ISO_INSTANT.format(timestamp),
      request.country,
      request.client,
      request.professional,
      request.purpose,
      collected.assembled!!.sections.filter { it.entries > 0 }.map { it.title },
      collected.unavailable.isNotEmpty(),
    )
  }
}
