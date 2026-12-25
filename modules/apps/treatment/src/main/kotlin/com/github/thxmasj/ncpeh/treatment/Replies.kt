package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.inbox.ResponseEventType
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/// A response of the application to the browser
///
/// @param headers the header fields, in order, where a name may repeat, e.g. `Set-Cookie` for each cookie set
@JvmRecord
internal data class Reply(val status: Int, val headers: List<Headers.Field>, val body: String)

/// The responses of the application, created by the transitions of the sessions and the lookups
internal object Replies {

  @JvmField
  val ReplyCreated = ResponseEventType(
    "Reply created",
    UUID.fromString("07abc823-10ce-4802-affd-fa450a4f3ac5"),
    DataType.json(Reply::class.java),
  )

  /// No script at all, and styles only of the page itself, so that nothing a narrative might bring is run or loaded
  private val securityHeaders: Headers = Headers.builder()
    .add("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
    .add("X-Content-Type-Options", "nosniff")
    .add("Referrer-Policy", "same-origin")
    .build()

  fun html(status: Int, html: String) =
    Reply(status, noStore().add("Content-Type", "text/html;charset=UTF-8").build().fields(), html)

  /// A page of 503 Service Unavailable, with when to try again
  fun unavailable(html: String, retryAfterSeconds: Int) =
    Reply(503, noStore().add("Content-Type", "text/html;charset=UTF-8").add("Retry-After", retryAfterSeconds.toString()).build().fields(), html)

  fun text(status: Int, text: String) =
    Reply(status, securityHeaders.plus("Content-Type", "text/plain;charset=UTF-8").fields(), text)

  fun redirect(location: String, vararg cookies: String): Reply {
    val headers = noStore().add("Location", location)
    cookies.forEach { headers.add("Set-Cookie", it) }
    return Reply(303, headers.build().fields(), "")
  }

  fun methodNotAllowed(allow: String) = Reply(405, securityHeaders.plus("Allow", allow).fields(), "")

  /// The reply setting a cookie as well, after any cookies it sets already
  fun withCookie(reply: Reply, cookie: String) =
    Reply(reply.status, Headers.of(reply.headers).plus("Set-Cookie", cookie).fields(), reply.body)

  private fun noStore(): Headers.Builder = Headers.builder().add(securityHeaders).add("Cache-Control", "no-store")

  fun response(reply: Reply, correlationId: String): HttpResponse<ByteArray> = HttpResponse(
    reply.status,
    reasonPhrase(reply.status),
    Headers.of(reply.headers).plus("X-Correlation-Id", correlationId),
    if (reply.body.isEmpty()) null else reply.body.toByteArray(UTF_8),
  )

  private fun reasonPhrase(status: Int) = when (status) {
    200 -> "OK"
    303 -> "See Other"
    400 -> "Bad Request"
    401 -> "Unauthorized"
    403 -> "Forbidden"
    404 -> "Not Found"
    405 -> "Method Not Allowed"
    502 -> "Bad Gateway"
    503 -> "Service Unavailable"
    else -> "Status $status"
  }
}
