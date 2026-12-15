package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession
import com.github.thxmasj.backend.core.EntitySelector.newEntityId
import com.github.thxmasj.backend.core.EntityType
import com.github.thxmasj.backend.core.EntityType.Begin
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
import com.github.thxmasj.backend.http.Masking
import com.github.thxmasj.backend.http.inbox.HttpInbox.Request
import com.github.thxmasj.backend.http.outbox.HttpClient
import com.github.thxmasj.backend.http.outbox.HttpOutbox
import com.github.thxmasj.backend.transport.outbox.AtMostOnceDispatcher
import com.github.thxmasj.backend.transport.outbox.DispatchContext
import com.github.thxmasj.ncpeh.treatment.Replies.ReplyCreated
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.UUID

/// The lookups of Patient Summaries, an entity type, `Patient summary lookup`, with an entity for each summary a doctor
/// looks up. Its event log is the trail of what was asked of the Norwegian contact point, for which doctor and for what
/// purpose, and how it answered, but not the summaries, which are only shown.
///
/// ```
/// Begin --Lookup started--> Looking --Summary shown--> Shown
///                                   --Patient not found--> NotShown
///                                   --Summary refused--> NotShown
///                                   --Contact point failed--> NotShown
///                                   --Contact point unavailable--> NotShown
/// ```
///
/// The contact point is asked by an at-most-once outbox request, as a doctor is waiting: it is sent once, with the
/// entity id of the lookup as `X-Request-Id`, and a lookup it doesn't answer in time is told the doctor rather than
/// asked again. The request of the doctor's browser, which started the lookup in its session, waits meanwhile, and the
/// lookup answers it with the summary or a page telling why there is none.
internal class Lookups(private val ncpehUrl: URI, timeout: Duration, client: HttpClient) {

  /// The states of a lookup, whose names Kotlin enums can't give [State], as their `name` is a property
  object States {
    val Looking: State = State.of("Looking")
    val Shown: State = State.of("Shown")
    val NotShown: State = State.of("NotShown")
  }

  /// A summary looked up by a doctor
  ///
  /// @param purpose        `TREAT`, or `ETREAT` for emergency treatment
  /// @param professional   the `sub` of the doctor at the identity provider
  /// @param name           the name of the doctor
  /// @param role           the role of the doctor
  /// @param organisation   the organisation of the doctor, or null for none
  @JvmRecord
  data class Lookup(
    val identifier: String,
    val purpose: String,
    val professional: String,
    val name: String,
    val role: String,
    val organisation: String?,
  )

  /// The lookup to send, with the id of its entity, which is the `X-Request-Id`
  @JvmRecord
  data class Outgoing(val requestId: UUID, val lookup: Lookup)

  /// The answer of the contact point: its status and body
  @JvmRecord
  data class Answer(val status: Int, val body: String?)

  /// The outcome of a lookup, as stored: the status the contact point answered with, or null if it didn't, and why
  /// no summary was shown
  @JvmRecord
  data class Outcome(val status: Int?, val reason: String?)

  val entityType: EntityType = EntityType.of("Patient summary lookup", UUID.fromString("fbc26a34-6b9d-4bb6-91d2-5cc1e4ea708b")) { transitions() }

  private val summaries: AtMostOnceDispatcher<Outgoing, HttpRequest<Void>>

  init {
    // The summary, the patient's health data, is masked in the event log of the outbox request, and the identifier of
    // the patient, which is the lookup's
    val summaryRequest = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.string())
      .forwarder(client)
      .inflightTimeout(timeout)
      .processType(entityType)
      .onNotSent(ContactPointUnavailable) { _ -> "The contact point was not asked in time" }
      .onMissingResponse(ContactPointUnavailable) { _ -> "The contact point didn't answer in time" }
      .onInvalidResponseRejection(ContactPointUnavailable) { d -> "The contact point answered with what can't be read: ${d.t2()}" }
      .onInvalidResponseUnknown(ContactPointUnavailable) { d -> "The contact point answered with what can't be read: ${d.t2()}" }
      .contentParser { r -> Validated.valid(r.body()?.toString(UTF_8)) }
      .onSuccess(ApiAnswered) { r -> Answer(r.statusCode(), r.body()) }
      .onFailure(ApiAnswered) { r -> Answer(r.statusCode(), r.body()) }
      .onValidResponseUnknown(ApiAnswered) { r -> Answer(r.statusCode(), r.body()) }
      .isAccepted { r -> r.statusCode() == 200 }
      .isRejected { r -> r.statusCode() >= 400 }
      .isRejectedByInvalidResponse { d -> d.t1().statusCode() >= 400 }
      .masking(Masking.queryParameters("identifier").andResponseBody())
      .build("Patient summary request", UUID.fromString("2e994498-010d-4530-844b-eacddc4dd806"))
    summaries = AtMostOnceDispatcher.of(summaryRequest) { outgoing: Outgoing -> request(outgoing) }
  }

  private fun request(outgoing: Outgoing): HttpRequest<Void> {
    val lookup = outgoing.lookup
    val headers = Headers.builder()
      .add("Accept", "application/fhir+json")
      .add("X-Request-Id", outgoing.requestId.toString())
      .add("X-Professional-Id", lookup.professional)
      .add("X-Professional-Name", lookup.name)
      .add("X-Professional-Role", lookup.role)
      .add("X-Purpose-Of-Use", lookup.purpose)
    lookup.organisation?.let { headers.add("X-Professional-Organisation", it) }
    return HttpRequest.create(
      Method.GET,
      URI.create("${ncpehUrl.toString().trimEnd('/')}/Patient/\$summary?identifier=" + URLEncoder.encode("$IDENTIFIER_SYSTEM|${lookup.identifier}", UTF_8)),
      headers.build(),
    )
  }

  private fun transitions(): Map<State, List<TransitionModel<*, *>>> = mapOf(
    Begin to listOf(
      onEvent(LookupStarted).to(States.Looking)
        .assemble { c -> tuple(Outgoing(c.log().entityId(), c.input()), DispatchContext.of(c)) }
        .trigger(summaries.requestDispatched()).withReactive { d -> summaries.input(d.t2(), d.t1()) }
        .on(summaries.outbox()).identifiedBy(newEntityId())
        .output { d -> d.t1().t1().lookup },
    ),
    States.Looking to listOf(
      onEvent(ApiAnswered).to(States.Shown)
        .assemble { c -> tuple(c.input(), if (c.input().status == 200) c.input().body?.let { Pages.summary(it) } else null, c.log().one(LookupStarted)) }
        .`when` { it.t2() != null }.then(shown()) { Shown(it.t1().status, it.t3().name, it.t2()!!) }
        .`when` { it.t1().status == 404 }.then(notShown(PatientNotFound, Severity.Info)) { notShown(it.t1(), it.t3()) }
        .`when` { it.t1().status == 403 }.then(notShown(SummaryRefused, Severity.Warning)) { notShown(it.t1(), it.t3()) }
        .otherwise(notShown(ContactPointFailed, Severity.Warning)) { notShown(it.t1(), it.t3()) },
      onEvent(ContactPointUnavailable).to(States.NotShown).severity(Severity.Warning)
        .assemble { c -> tuple(c.input(), c.log().one(LookupStarted).name) }
        .trigger(ReplyCreated).with { d -> Replies.html(502, Pages.message(d.t2(), "No answer from Norway", "The Norwegian contact point didn't answer in time. Please try again.")) }
        .on(Request).identifiedBy(entityIdFromSession())
        .output { d -> d.t1().t1() },
    ),
    States.Shown to listOf(),
    States.NotShown to listOf(),
  )

  /// A summary to show, which isn't stored
  @JvmRecord
  internal data class Shown(val status: Int, val doctor: String, val summary: Pages.Summary)

  /// An answer which isn't a summary, with the message of the contact point, if it had one
  @JvmRecord
  internal data class NotShownAnswer(val status: Int, val diagnostics: String?, val doctor: String)

  private fun notShown(answer: Answer, lookup: Lookup) = NotShownAnswer(answer.status, Pages.diagnostics(answer.body), lookup.name)

  private fun shown(): TransitionModel<Shown, Outcome> =
    onEvent(SummaryShown).to(States.Shown)
      .assembleInput()
      .trigger(ReplyCreated).with { Replies.html(200, Pages.summary(it.doctor, it.summary)) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output { d -> Outcome(d.t1().status, null) }

  private fun notShown(eventType: EventType<NotShownAnswer, Outcome>, severity: Severity): TransitionModel<NotShownAnswer, Outcome> =
    onEvent(eventType).to(States.NotShown).severity(severity)
      .assembleInput()
      .trigger(ReplyCreated).with { page(it) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output { d -> Outcome(d.t1().status, d.t1().diagnostics) }

  /// The page telling the doctor why there is no summary, with the message of the contact point
  private fun page(answer: NotShownAnswer): Reply {
    val detail = answer.diagnostics?.let { " ($it)" } ?: ""
    return when (answer.status) {
      404 -> Replies.html(404, Pages.message(answer.doctor, "Patient not found", "The Norwegian contact point has no patient with this identifier.$detail"))
      403 -> Replies.html(403, Pages.message(answer.doctor, "Summary not available", "The Norwegian contact point refused to give the Patient Summary.$detail"))
      503 -> Replies.html(503, Pages.message(answer.doctor, "Temporarily unavailable", "The Norwegian contact point can't answer at the moment. Please try again later.$detail"))
      else -> Replies.html(502, Pages.message(answer.doctor, "Summary not available", "The Norwegian contact point failed to give the Patient Summary (status ${answer.status}).$detail"))
    }
  }

  companion object {

    /// The system of Norwegian national identity numbers and D numbers
    const val IDENTIFIER_SYSTEM = "urn:oid:2.16.578.1.12.4.1.4.1"

    /// A lookup started by the session of a doctor, in the session of the browser's request, which it answers
    @JvmField
    val LookupStarted: EventType<Lookup, Lookup> = EventType.of(
      "Lookup started",
      UUID.fromString("bc569a91-b381-43ff-847e-0edfbd618000"),
      DataType.json(Lookup::class.java),
    )
    /// The answer of the contact point, which is never stored, as one of its outcomes always is
    private val ApiAnswered: EventType<Answer, Void> = EventType.of(
      "Contact point answered",
      UUID.fromString("665c6342-68d5-45eb-ae97-bb4c9be0c8e5"),
      DataType.json(Answer::class.java),
      DataType.none(),
    )
    private val SummaryShown: EventType<Shown, Outcome> = EventType.of(
      "Summary shown",
      UUID.fromString("1a2ec192-6117-4e8d-93cc-dd8155ff3804"),
      DataType.json(Shown::class.java),
      DataType.json(Outcome::class.java),
    )
    private val PatientNotFound: EventType<NotShownAnswer, Outcome> = EventType.of(
      "Patient not found",
      UUID.fromString("50c88f1a-0737-4fb2-b42d-c765e6e9d29d"),
      DataType.json(NotShownAnswer::class.java),
      DataType.json(Outcome::class.java),
    )
    /// The contact point refused, e.g. as the patient opted out or the purpose isn't allowed
    private val SummaryRefused: EventType<NotShownAnswer, Outcome> = EventType.of(
      "Summary refused",
      UUID.fromString("22a02c75-116e-45dc-bfeb-70a6e0fc5440"),
      DataType.json(NotShownAnswer::class.java),
      DataType.json(Outcome::class.java),
    )
    /// The contact point answered with an error or what isn't a summary
    private val ContactPointFailed: EventType<NotShownAnswer, Outcome> = EventType.of(
      "Contact point failed",
      UUID.fromString("0e44681c-cb82-442b-a1cb-22f219815844"),
      DataType.json(NotShownAnswer::class.java),
      DataType.json(Outcome::class.java),
    )
    /// The contact point wasn't asked, or didn't answer, in time
    private val ContactPointUnavailable: EventType<String, String> = EventType.of(
      "Contact point unavailable",
      UUID.fromString("77302f49-3be8-4550-8a74-1bdf0d31177f"),
      DataType.string(),
    )
  }
}
