package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.inbox.ResponseEventType
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/// A response of the portal to the browser
///
/// @param headers the header fields, in order, where a name may repeat, e.g. `Set-Cookie` for each cookie set
@JvmRecord
internal data class Reply(val status: Int, val headers: List<Headers.Field>, val body: String)

/// The responses of the portal to the browser, created by the transitions of the sessions and the access logs
internal object Replies {

  @JvmField
  val ReplyCreated = ResponseEventType(
    "Reply created",
    UUID.fromString("3204580c-de01-463b-b530-ddd15f523149"),
    DataType.json(Reply::class.java),
  )

  /// No script at all, and styles only of the page itself, and nothing kept by the browser or a proxy
  private fun pageHeaders(): Headers.Builder = Headers.builder()
    .add("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
    .add("X-Content-Type-Options", "nosniff")
    .add("Referrer-Policy", "same-origin")
    .add("Cache-Control", "no-store")

  fun html(status: Int, html: String) =
    Reply(status, pageHeaders().add("Content-Type", "text/html;charset=UTF-8").build().fields(), html)

  /// A page of 503 Service Unavailable, with when to try again
  fun unavailable(html: String, retryAfterSeconds: Int) =
    Reply(503, pageHeaders().add("Content-Type", "text/html;charset=UTF-8").add("Retry-After", retryAfterSeconds.toString()).build().fields(), html)

  fun redirect(location: String, vararg cookies: String): Reply {
    val headers = pageHeaders().add("Location", location)
    cookies.forEach { headers.add("Set-Cookie", it) }
    return Reply(303, headers.build().fields(), "")
  }

  fun response(reply: Reply, correlationId: String?): HttpResponse<ByteArray> = HttpResponse(
    reply.status,
    reasonPhrase(reply.status),
    Headers.of(reply.headers).let { h -> correlationId?.let { h.plus("X-Correlation-Id", it) } ?: h },
    if (reply.body.isEmpty()) null else reply.body.toByteArray(UTF_8),
  )

  private fun reasonPhrase(status: Int) = when (status) {
    200 -> "OK"
    303 -> "See Other"
    400 -> "Bad Request"
    401 -> "Unauthorized"
    403 -> "Forbidden"
    502 -> "Bad Gateway"
    503 -> "Service Unavailable"
    else -> "Status $status"
  }
}
