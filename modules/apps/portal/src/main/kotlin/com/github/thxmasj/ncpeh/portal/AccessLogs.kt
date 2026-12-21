package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.CreationMode.CreateIfNotExists
import com.github.thxmasj.backend.core.EntitySelector.entityId
import com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession
import com.github.thxmasj.backend.core.EntityType
import com.github.thxmasj.backend.core.EntityType.Begin
import com.github.thxmasj.backend.core.EventType
import com.github.thxmasj.backend.core.IdEntityType
import com.github.thxmasj.backend.core.State
import com.github.thxmasj.backend.core.TransitionModel
import com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent
import com.github.thxmasj.backend.core.Tuples.tuple
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.ResponseEventType
import com.github.thxmasj.backend.transport.kafka.inbox.KafkaInbox
import java.util.UUID

/// A health professional who saw a summary, as the disclosure names them
@JvmRecord
internal data class Professional(val id: String, val name: String, val role: String, val organisation: String?)

/// A disclosure of the summary of a patient, as the contact point publishes it, with who saw it, from which country,
/// and for what purpose. It has no health information.
@JvmRecord
internal data class Disclosure(
  val request: UUID,
  val patient: String,
  val disclosedAt: String,
  val country: String,
  val client: String,
  val professional: Professional,
  val purpose: String,
  val sections: List<String>,
  val partial: Boolean,
)

/// What a lookup of an access log answers with: the disclosures of the patient's summary, the first first
@JvmRecord
internal data class Report(val patient: String, val disclosures: List<Disclosure>)

/// The access logs, an entity type, `Access log`, with an entity for each patient whose summary has been disclosed,
/// with the disclosures of it, which a citizen portal would show the patient.
///
/// ```
/// Begin --Disclosure logged--> Open --Disclosure logged--> Open
/// ```
///
/// A log is looked up by `Access log looked up`, and shown in the page of the portal by `Access log viewed`, which the
/// session of the patient signed in triggers, neither of which is stored. A patient whose summary has never been
/// disclosed has no log, and the page of it is shown by a new entity, which goes to `Empty`, but is not stored, as the
/// view isn't.
///
/// A disclosure comes from Kafka, consumed by the portal or delivered by the Functions host, or over HTTP, delivered by
/// the contact point. Either way it is logged by `Disclosure logged`, and only the inbox it is answered on differs: a
/// disclosure delivered over HTTP comes as `Disclosure received`, which is not stored, and chooses the transition
/// answering it.
///
/// A log is found by the patient's identifier, which it claims as an id when it is created. The disclosures of a
/// patient are on the same partition, as the contact point publishes them with the patient as their key, and are
/// logged in order. Should two logs of a patient be created at once all the same, e.g. while the partitions are
/// assigned anew, the second fails to claim the identifier, and its disclosure is consumed again, and logged in the
/// first.
internal object AccessLogs {

  private object States {
    val Open: State = State.of("Open")

    /// Where the view of a patient without a log goes, which no entity is ever in, as nothing of it is stored
    val Empty: State = State.of("Empty")
  }

  val PatientIdentifierClaimed: EventType<String, String> = EventType.of(
    "Patient identifier claimed",
    UUID.fromString("8429c441-5f89-455c-8166-9dfa6d471e02"),
    DataType.string(),
  )

  /// The patients' identifiers of the access logs, which share their entity ids
  val PatientIds: IdEntityType = IdEntityType.of(
    "Access log patient",
    UUID.fromString("b0d04b33-1c63-4c3c-bf68-7bfc0b632e58"),
    PatientIdentifierClaimed,
  )

  val DisclosureLogged: EventType<Disclosure, Disclosure> = EventType.of(
    "Disclosure logged",
    UUID.fromString("3fac3d2a-0054-4d1d-b8bc-c4f59972269e"),
    DataType.json(Disclosure::class.java),
  )

  /// A disclosure delivered over HTTP, which is not stored, as it is logged by [DisclosureLogged]
  val DisclosureReceived: EventType<Disclosure, Void> = EventType.of(
    "Disclosure received",
    UUID.fromString("6b2e9d14-8f3a-4c57-a0e1-3d9b7c5f2a68"),
    DataType.json(Disclosure::class.java),
    DataType.none(),
  )

  /// A lookup of a log, which is not stored, as it changes nothing
  val AccessLogLookedUp: EventType.NotStored<String, String> = EventType.notStored(
    "Access log looked up",
    UUID.fromString("d227ca34-be4c-4dbc-b2e6-9306a284a476"),
    DataType.string(),
  )

  /// The patient viewing their log, signed in
  ///
  /// @param patient their national identity number
  /// @param name    their name, as the identity provider tells it
  @JvmRecord
  data class Viewer(val patient: String, val name: String)

  /// A view of a log in the page of the portal, by the patient signed in, which is not stored, as it changes nothing. A
  /// patient without a log is viewed too, as a new entity, which is not stored either.
  val AccessLogViewed: EventType.NotStored<Viewer, Viewer> = EventType.notStored(
    "Access log viewed",
    UUID.fromString("e4b4330f-4a3f-4d24-8f47-3cc36e735ccd"),
    DataType.json(Viewer::class.java),
  )

  @JvmField
  val AccessLogReported = ResponseEventType(
    "Access log reported",
    UUID.fromString("5f4d6402-a3b2-4d54-8edd-7b6e04081bf6"),
    DataType.json(Report::class.java),
  )

  val entityType: EntityType = EntityType.of("Access log", UUID.fromString("54ea5a34-6a17-46e7-b085-c167075ea408")) {
    mapOf<State, List<TransitionModel<*, *>>>(
      Begin to listOf(created(Transport.Kafka), received(created(Transport.Http)), viewed(States.Empty)),
      States.Open to listOf(logged(Transport.Kafka), received(logged(Transport.Http)), reported(), viewed(States.Open)),
      States.Empty to listOf(),
    )
  }

  /// The inbox a disclosure came by, which it is answered on
  private enum class Transport { Kafka, Http }

  /// A disclosure delivered over HTTP, logged by the transition chosen, which answers it on the HTTP inbox
  private fun received(logged: TransitionModel<Disclosure, Disclosure>): TransitionModel<Disclosure, Void> =
    onEvent(DisclosureReceived).toSelf()
      .assembleInput()
      .otherwise(logged) { it }

  /// The first disclosure of a patient, which creates their log and claims their identifier for it
  private fun created(transport: Transport): TransitionModel<Disclosure, Disclosure> {
    val claimed = onEvent(DisclosureLogged).to(States.Open)
      .assemble { c -> tuple(c.input(), c.entityId(), c.eventReference()) }
      .trigger(PatientIdentifierClaimed).with { d -> d.t1().patient }
      .on(PatientIds).identifiedBy { d -> entityId(d.t2(), CreateIfNotExists) }
      // Fails the transition, so that nothing is stored and the disclosure is consumed or delivered again, rather
      // than a second log of the patient being created
      .map { d -> if (d.t2().isIdExists) throw IllegalStateException("The access log of the patient was created at the same time") else d.t1() }
    return when (transport) {
      Transport.Kafka -> claimed
        .trigger(KafkaInbox.RequestCompleted).with { d -> tuple("Disclosure logged", d.t3()) }
        .on(KafkaInbox.Request).identifiedBy(entityIdFromSession())
        .output { d -> d.t1().t1() }
      Transport.Http -> claimed
        .trigger(HttpInbox.RequestCompleted).with { d -> tuple("Disclosure logged", d.t3()) }
        .on(HttpInbox.Request).identifiedBy(entityIdFromSession())
        .output { d -> d.t1().t1() }
    }
  }

  private fun logged(transport: Transport): TransitionModel<Disclosure, Disclosure> {
    val assembled = onEvent(DisclosureLogged).toSelf()
      .assemble { c -> tuple(c.input(), c.eventReference()) }
    return when (transport) {
      Transport.Kafka -> assembled
        .trigger(KafkaInbox.RequestCompleted).with { d -> tuple("Disclosure logged", d.t2()) }
        .on(KafkaInbox.Request).identifiedBy(entityIdFromSession())
        .output { d -> d.t1().t1() }
      Transport.Http -> assembled
        .trigger(HttpInbox.RequestCompleted).with { d -> tuple("Disclosure logged", d.t2()) }
        .on(HttpInbox.Request).identifiedBy(entityIdFromSession())
        .output { d -> d.t1().t1() }
    }
  }

  /// The disclosures of the log looked up
  private fun reported(): TransitionModel<String, String> =
    onEvent(AccessLogLookedUp).to(States.Open)
      .assemble { c -> Report(c.input(), c.log().all(DisclosureLogged)) }
      .trigger(AccessLogReported).with { it }
      .on(HttpInbox.Request).identifiedBy(entityIdFromSession())
      .output { d -> d.t1().patient }

  /// The page of the disclosures of the log, viewed by the patient, of which a new entity has none, answering the
  /// browser
  private fun viewed(state: State): TransitionModel<Viewer, Viewer> =
    onEvent(AccessLogViewed).to(state)
      .assemble { c -> tuple(c.input(), Report(c.input().patient, c.log().all(DisclosureLogged))) }
      .trigger(Replies.ReplyCreated).with { d -> Replies.html(200, Pages.log(d.t2(), d.t1().name)) }
      .on(HttpInbox.Request).identifiedBy(entityIdFromSession())
      .output { d -> d.t1().t1() }
}
