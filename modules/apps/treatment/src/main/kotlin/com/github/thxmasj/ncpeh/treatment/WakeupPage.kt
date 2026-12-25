package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession
import com.github.thxmasj.backend.core.EntityType
import com.github.thxmasj.backend.core.EntityType.Begin
import com.github.thxmasj.backend.core.EventType
import com.github.thxmasj.backend.core.State
import com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent
import com.github.thxmasj.backend.core.Validated
import com.github.thxmasj.backend.http.HttpRequest
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.inbox.HttpInbox.Request
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest
import com.github.thxmasj.ncpeh.treatment.Replies.ReplyCreated
import java.util.UUID

/// The page a browser is shown while the database wakes up (see [Wakeup]), saying that the system is starting up
/// again, with an estimate of how long it takes, which reloads itself. It is answered by [request], a request not
/// stored, on an entity type not stored, so that the state machine reads and stores nothing for it.
internal class WakeupPage(private val wakeup: Wakeup) {

  /// A page asked for while the database hasn't answered, with how long the database is expected to take still
  @JvmRecord
  data class Waiting(val path: String, val secondsLeft: Long)

  /// The pages a browser asks for while the database hasn't answered, which go first in the inbox, as the first
  /// request matching takes a request. A navigation of a browser accepts `text/html`.
  val request: HttpInboxRequest<Waiting> = HttpInboxRequest
    .matching { m -> !wakeup.isAwake && m.method() == Method.GET && acceptsHtml(m) }
    .contentParser { m -> Validated.valid(Waiting(m.uri().path, wakeup.remaining().toSeconds())) }
    .notStored()
    .process(WakeupPageRequested, entityType, { r -> r.body() }, HttpInboxRequest.newEntity())
    .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
    .build("Wake-up page request", UUID.fromString("9b0f5d1e-3c7a-4f62-8e14-5a2d6c9b7f03"))

  companion object {

    /// How often the page reloads, in seconds
    private const val RELOAD_SECONDS = 5

    private fun acceptsHtml(request: HttpRequest<ByteArray>): Boolean =
      request.headers().firstValue("Accept").map { it.contains("text/html") }.orElse(false)

    private val Shown: State = State.of("Shown")

    /// Not stored, so a wake-up is an entity of the session only
    private val WakeupPageRequested: EventType.NotStored<Waiting, Waiting> = EventType.notStored(
      "Wake-up page requested",
      UUID.fromString("2e8c4a71-9d5b-4f36-a0c2-7b1e3f6d8a94"),
      DataType.json(Waiting::class.java),
    )

    /// A page asked for while the database is waking up, which is not stored
    private val entityType: EntityType = EntityType.of("Wake-up", UUID.fromString("c6a3e9f2-1b4d-4c87-9e5a-0f2d7b8c6e13")) {
      mapOf(
        Begin to listOf(
          onEvent(WakeupPageRequested).to(Shown)
            .assembleInput()
            .trigger(ReplyCreated).with { w -> Replies.unavailable(Pages.wakingUp(w.secondsLeft, RELOAD_SECONDS), RELOAD_SECONDS) }
            .on(Request).identifiedBy(entityIdFromSession())
            .output { d -> d.t1() },
        ),
        Shown to listOf(),
      )
    }
  }
}
