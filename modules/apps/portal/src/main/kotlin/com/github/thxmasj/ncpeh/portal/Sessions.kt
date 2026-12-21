package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector
import com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession
import com.github.thxmasj.backend.core.EntitySelector.idEvent
import com.github.thxmasj.backend.core.EntitySelector.newEntityId
import com.github.thxmasj.backend.core.EntityType
import com.github.thxmasj.backend.core.EntityType.Begin
import com.github.thxmasj.backend.core.EventType
import com.github.thxmasj.backend.core.IdEntityType
import com.github.thxmasj.backend.core.State
import com.github.thxmasj.backend.core.TransitionModel
import com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent
import com.github.thxmasj.backend.core.Tuples.tuple
import com.github.thxmasj.backend.core.Validated
import com.github.thxmasj.backend.http.HttpRequest
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.Masking
import com.github.thxmasj.backend.http.inbox.Cookies
import com.github.thxmasj.backend.http.inbox.Form
import com.github.thxmasj.backend.http.inbox.HttpInbox.Request
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest
import com.github.thxmasj.backend.http.inbox.OpenIdConnectClient
import com.github.thxmasj.backend.http.inbox.Secrets
import com.github.thxmasj.backend.http.outbox.HttpClient
import com.github.thxmasj.backend.http.outbox.HttpOutbox
import com.github.thxmasj.backend.transport.outbox.AtMostOnceDispatcher
import com.github.thxmasj.backend.transport.outbox.DispatchContext
import com.github.thxmasj.ncpeh.portal.Replies.ReplyCreated
import com.github.thxmasj.ncpeh.portal.Replies.html
import com.github.thxmasj.ncpeh.portal.Replies.redirect
import com.nimbusds.jwt.JWTClaimsSet
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.Optional
import java.util.UUID
import reactor.core.publisher.Mono

/// The sessions of the patients, an entity type, `Citizen session`, whose events are what a patient did: signing in
/// with the identity provider, viewing their access log and signing out.
///
/// ```
/// Begin --Sign-in started--> SigningIn --Code redemption requested--> Redeeming --User signed in--> SignedIn
///       --Sign-in unavailable--> Failed --Sign-in failed--> Failed              --Sign-in failed--> Failed
///                                                                               --Token request failed--> Failed
/// SignedIn --Log viewed--> SignedIn, viewing the Access log of the patient, which answers the browser
///          --Session expired--> Expired
///          --User signed out--> SignedOut
/// ```
///
/// A patient signs in by the authorization code flow of OpenID Connect with PKCE, as the doctors of the treatment app
/// do, at the same identity provider, which signs them in with the eID. The subject of the ID token is the patient's
/// national identity number, and a patient is shown the access log of that number only. Someone whose subject isn't
/// one, e.g. a doctor, is refused.
///
/// The secret of a sign-in, of which the PKCE verifier and the nonce are derived, is kept in a cookie of the browser
/// only sent to the callback, and only its hash and nonce in the event log. The code the patient returns with is
/// redeemed by an at-most-once outbox request, as a code can be redeemed only once, whose response the session
/// verifies the ID token of. A patient signed in has a session cookie with a token, the hash of which identifies the
/// session.
internal class Sessions(
  private val provider: OpenIdConnectClient,
  private val settings: Settings,
  forwarder: HttpClient,
) {

  /// What the sessions need of the configuration
  ///
  /// @param secure whether the cookies are only sent over HTTPS
  data class Settings(val sessionLifetime: Duration, val secure: Boolean)

  /// The states of a session, whose names Kotlin enums can't give [State], as their `name` is a property
  object States {
    val SigningIn: State = State.of("SigningIn")
    val Redeeming: State = State.of("Redeeming")
    val SignedIn: State = State.of("SignedIn")
    val Failed: State = State.of("Failed")
    val SignedOut: State = State.of("SignedOut")
    val Expired: State = State.of("Expired")
    val Refused: State = State.of("Refused")
  }

  /// A patient signed in with the identity provider, as told by the claims of the ID token
  ///
  /// @param subject the patient's national identity number
  @JvmRecord
  data class User(val subject: String, val name: String?) {
    val displayName: String get() = name ?: subject
  }

  /// A sign-in started
  ///
  /// @param secret           the secret the PKCE verifier and the nonce are derived from, kept in the browser, which
  ///                         is null in the event log
  /// @param secretHash       the hash of the secret, by which the callback is found to be of the browser the sign-in
  ///                         was started in
  /// @param nonce            the nonce of the secret, which the ID token must have
  /// @param authorizationUrl where the patient signs in, with the entity id of the session as state
  @JvmRecord
  data class Start(val secret: String?, val secretHash: String, val nonce: String, val authorizationUrl: URI) {
    /// The sign-in as stored, without the secret
    fun stored() = Start(null, secretHash, nonce, authorizationUrl)

    /// Whether the secret of the cookie is the one of the sign-in, by its hash
    fun isSecret(cookieSecret: String?) = cookieSecret != null && Secrets.matches(Secrets.hash(cookieSecret), secretHash)
  }

  /// The patient returning from the identity provider
  ///
  /// @param state  the entity id of the session, the state of the authorization request
  /// @param secret the secret of the sign-in from the cookie of the browser, or null if it has none
  @JvmRecord
  data class Callback(val state: String, val code: String?, val error: String?, val secret: String?) {
    /// The callback as stored, without the code and the secret
    fun stored() = Callback(state, null, error, null)
  }

  /// The code to redeem, with the secret its PKCE verifier is derived from, which is not stored
  @JvmRecord
  data class Redemption(val code: String, val secret: String)

  /// A patient signed in
  ///
  /// @param expiresAt when the session expires, in seconds since the epoch
  @JvmRecord
  data class SignedIn(val user: User, val expiresAt: Long)

  /// A sign-in which failed, e.g. as the patient cancelled at the identity provider
  ///
  /// @param status the status code of the page telling the patient
  @JvmRecord
  data class Failure(val error: String, val description: String, val status: Int)

  /// The sessions of the patients
  val entityType: EntityType = EntityType.of("Citizen session", UUID.fromString("77793f1f-d5fe-4cd2-9a7e-2c1b764aa258")) { transitions() }

  private val tokenRequests: AtMostOnceDispatcher<Redemption, HttpRequest<String>>

  /// The requests of the sessions, in the order they are matched in, as the first matching one takes a request
  val requests: List<HttpInboxRequest<*>>

  init {
    // The token request is masked in the event log, its code, PKCE verifier and client secret, and the tokens of its
    // response
    val tokenRequest = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.string())
      .responsePayloadType(DataType.string())
      .forwarder(forwarder)
      .inflightTimeout(Duration.ofSeconds(10))
      .processType(entityType)
      .onNotSent(TokenRequestFailed)
      .onMissingResponse(TokenRequestFailed)
      .onInvalidResponseRejection(TokenRequestFailed)
      .onInvalidResponseUnknown(TokenRequestFailed)
      .contentParser { m -> Validated.valid(m.body()?.toString(UTF_8) ?: "") }
      .onSuccess(TokenReceived) { r -> r.body() }
      .onFailure(TokenRequestFailed)
      // A valid response which is neither accepted nor rejected, e.g. a redirect, fails the sign-in too, so that it is
      // answered
      .onValidResponseUnknown(TokenRequestFailed)
      .isAccepted { r -> r.statusCode() == 200 }
      .isRejected { r -> r.statusCode() >= 400 }
      .isRejectedByInvalidResponse { d -> d.t1().statusCode() >= 400 }
      .masking(Masking.formFields("code", "code_verifier").andResponseBody())
      .build("Token request", UUID.fromString("54ac6928-1fd7-498f-ac60-62895ceab129"))
    tokenRequests = AtMostOnceDispatcher.reactive(tokenRequest) { _, r: Redemption -> provider.tokenRequest(r.code, r.secret) }

    // The patient returning from the identity provider, with the session as state. The code and the cookie with the
    // secret of the sign-in, which every cookie is, are masked.
    val callbackRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/callback" }
      .contentParser(::callback)
      .masking(Masking.queryParameters("code").andResponseBody())
      .process(CallbackReceived, entityType, { r -> r.body() }) { _, callback -> HttpInboxRequest.entityId(callback.state) }
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Callback request", UUID.fromString("72ac472e-09c2-4327-bae9-b0e69a0b575d"))
    // A patient signing in, in a new session
    val signInRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/signin" }
      .noContent()
      .masking(Masking.responseBody())
      .process(SignInRequested, entityType, HttpInboxRequest.newEntity())
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Sign-in request", UUID.fromString("edcffe02-eaa1-416d-a720-d73e9f95d494"))
    val signOutRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.POST && m.uri().path == "/signout" }
      .noContent()
      .masking(Masking.responseBody())
      .process(UserSignedOut, entityType) { m, _ -> Validated.valid(session(m)) }
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Sign-out request", UUID.fromString("1961ba40-197a-48fc-8176-f0ff7b8b91e8"))
    // The page of the access log requested with a session cookie, which is not kept, as it has the log
    val viewRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/log" && Cookies.value(m, SESSION_COOKIE) != null }
      .noContent()
      .masking(Masking.responseBody())
      .process(ViewRequested, entityType) { m, _ -> Validated.valid(session(m)) }
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("View request", UUID.fromString("ba13669c-34bb-4e4f-8d6a-23a7f106b98a"))
    requests = listOf(callbackRequest, signInRequest, signOutRequest, viewRequest)
  }

  private fun transitions(): Map<State, List<TransitionModel<*, *>>> {
    val signInFailed = signInFailed()
    return mapOf(
      Begin to listOf(
        // A sign-in, with the session as the state at the identity provider
        onEvent(SignInRequested).to(States.SigningIn)
          .assembleReactive { c ->
            val secret = Secrets.generate()
            provider.authorizationUrl(c.log().entityId().toString(), secret)
              .map { url -> Optional.of(Start(secret, Secrets.hash(secret), OpenIdConnectClient.nonce(secret), url)) }
              .onErrorResume { e ->
                System.err.println("Can't reach the identity provider: $e")
                Mono.just(Optional.empty())
              }
          }
          .`when` { it.isEmpty }.then(signInFailed(SignInUnavailable)) { _ ->
            Failure("temporarily_unavailable", "The identity provider can't be reached. Please try again later.", 502)
          }
          .otherwise(
            // The secret is kept in the browser, and only its hash and its nonce in the event log
            onEvent(SignInStarted).to(States.SigningIn)
              .assemble { c -> tuple(c.input(), c.log().entityId()) }
              .trigger(ReplyCreated).with { d -> redirect(d.t1().authorizationUrl.toString(), signInCookie(d.t2().toString(), d.t1().secret!!, SIGN_IN_LIFETIME)) }
              .on(Request).identifiedBy(entityIdFromSession())
              .output { d -> d.t1().t1() }.masked(Start::stored),
          ) { it.get() },
        // A session cookie of no session, e.g. of a database since emptied
        refused(States.Refused),
        signedOut(),
      ),
      States.SigningIn to listOf(
        onEvent(CallbackReceived).to(States.Redeeming)
          .assemble { c -> tuple(c.input(), c.log().one(SignInStarted)) }
          .`when` { !it.t2().isSecret(it.t1().secret) }.then(signInFailed) { _ ->
            Failure("invalid_request", "The sign-in has expired, or was started in another browser. Please sign in again.", 400)
          }
          .`when` { it.t1().error != null || it.t1().code == null }.then(signInFailed) { d ->
            Failure(d.t1().error ?: "server_error", "The sign-in failed at the identity provider: ${d.t1().error}", 401)
          }
          .otherwise(
            // The outbox tells the session the response, which then answers the browser
            onEvent(CodeRedemptionRequested).to(States.Redeeming)
              .assemble { c -> tuple(Redemption(c.input().code!!, c.input().secret!!), DispatchContext.of(c), c.input()) }
              .trigger(tokenRequests.requestDispatched()).withReactive { d -> tokenRequests.input(d.t2(), d.t1()) }
              .on(tokenRequests.outbox()).identifiedBy(newEntityId())
              .output { d -> d.t1().t3() }.masked(Callback::stored),
          ) { it.t1() },
      ),
      States.Redeeming to listOf(
        // The ID token is verified against the nonce, which is stored, as the secret isn't
        onEvent(TokenReceived).to(States.SignedIn)
          .assembleReactive { c ->
            val start = c.log().one(SignInStarted)
            val now = c.timestamp().toEpochSecond()
            provider.verifyWithNonce(c.input(), start.nonce)
              .map { Optional.of(it) }
              .onErrorResume { e ->
                System.err.println("Can't verify the ID token: $e")
                Mono.just(Optional.empty())
              }
              .map { claims -> tuple(claims, now) }
          }
          .`when` { it.t1().isEmpty }.then(signInFailed) { _ ->
            Failure("server_error", "The sign-in with the identity provider failed. Please try again.", 502)
          }
          // The eID signs in the doctors of the country of treatment too, for the treatment app
          .`when` { !isCitizen(it.t1().get()) }.then(signInFailed) { _ ->
            Failure("access_denied", "The sign-in gave no Norwegian national identity number. Please sign in as one of the citizens of Norway of the eID.", 403)
          }
          .otherwise(
            onEvent(UserSignedIn).to(States.SignedIn)
              // The token of the session cookie, of which only the hash is the id of the session
              .assemble { c -> tuple(c.input(), Secrets.generate(), c.entityId(), c.log().entityId()) }
              .trigger(TokenClaimed).with { d -> Secrets.hash(d.t2()) }.on(Tokens).identifiedBy { d -> newEntityId(d.t3()) }
              .trigger(ReplyCreated).with { d ->
                redirect(LOG_PATH, sessionCookie(d.t1().t2(), settings.sessionLifetime), signInCookie(d.t1().t4().toString(), "", Duration.ZERO))
              }
              .on(Request).identifiedBy(entityIdFromSession())
              .output { d -> d.t1().t1().t1() },
          ) { d -> SignedIn(user(d.t1().get()), d.t2() + settings.sessionLifetime.toSeconds()) },
        onEvent(TokenRequestFailed).to(States.Failed)
          .assembleInput()
          .trigger(ReplyCreated).with { _ -> html(502, Pages.message("Sign-in failed", "The sign-in with the identity provider failed. Please try again.")) }
          .on(Request).identifiedBy(entityIdFromSession())
          .output(),
      ),
      States.SignedIn to listOf(
        onEvent(ViewRequested).to(States.SignedIn)
          .assemble { c -> tuple(c.log().one(UserSignedIn), c.timestamp().toEpochSecond(), c.log().lastEventNumber()) }
          .`when` { it.t2() >= it.t1().expiresAt || it.t3() >= MAX_EVENTS }.then(
            onEvent(SessionExpired).to(States.Expired)
              .assembleInput()
              .trigger(ReplyCreated).with { _ -> ended() }
              .on(Request).identifiedBy(entityIdFromSession())
              .output(),
          ) { _ -> null }
          .otherwise(logViewed()) { it.t1().user },
        signedOut(),
        callbackRefused(),
      ),
      States.SignedOut to ended(States.SignedOut),
      States.Expired to ended(States.Expired),
      States.Refused to ended(States.Refused),
      States.Failed to listOf(callbackRefused(), signedOut()),
    )
  }

  /// The access log of the patient signed in viewed, by their national identity number, which answers the browser. A
  /// patient whose summary has never been disclosed has no log, and is viewed as a new one, which is not stored.
  private fun logViewed(): TransitionModel<User, Void> =
    onEvent(LogViewed).to(States.SignedIn)
      .assembleInput()
      .trigger(AccessLogs.AccessLogViewed).with { u -> AccessLogs.Viewer(u.subject, u.displayName) }
      .on(AccessLogs.entityType).identifiedBy { u -> idEvent(AccessLogs.PatientIdentifierClaimed, u.subject, EntitySelector.newEntity()) }
      .output()

  /// A session which has ended refuses the page requested with its cookie, and is signed out of again
  private fun ended(state: State): List<TransitionModel<*, *>> = listOf(refused(state), signedOut(), callbackRefused())

  private fun refused(state: State): TransitionModel<Void, Void> =
    onEvent(ViewRequested).to(state)
      .assembleInput()
      .otherwise(
        onEvent(ViewRefused).to(state)
          .assembleInput()
          .trigger(ReplyCreated).with { _ -> ended() }
          .on(Request).identifiedBy(entityIdFromSession())
          .output(),
      ) { it }

  private fun signedOut(): TransitionModel<Void, Void> =
    onEvent(UserSignedOut).to(States.SignedOut)
      .assembleInput()
      .trigger(ReplyCreated).with { _ -> redirect(LOG_PATH, sessionCookie("", Duration.ZERO)) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output()

  private fun callbackRefused(): TransitionModel<Callback, Void> =
    onEvent(CallbackReceived).toSelf()
      .assembleInput()
      .otherwise(
        onEvent(CallbackRefused).toSelf()
          .assembleInput()
          .trigger(ReplyCreated).with { _ -> html(400, Pages.message("Sign-in failed", "The sign-in has already been used. Please sign in again.")) }
          .on(Request).identifiedBy(entityIdFromSession())
          .output { d -> d.t1() }.masked(Callback::stored),
      ) { it }

  private fun signInFailed(eventType: EventType<Failure, Failure> = SignInFailed): TransitionModel<Failure, Failure> =
    onEvent(eventType).to(States.Failed)
      .assembleInput()
      .trigger(ReplyCreated).with { f -> html(f.status, Pages.message("Sign-in failed", f.description)) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output { d -> d.t1() }

  /// The session cookie removed, and the start page requested again
  private fun ended(): Reply = redirect(LOG_PATH, sessionCookie("", Duration.ZERO))

  /// The cookie with the token of the session, sent with every page
  private fun sessionCookie(token: String, maxAge: Duration) =
    "$SESSION_COOKIE=$token; Path=/; Max-Age=${maxAge.toSeconds()}; HttpOnly; SameSite=Lax" + if (settings.secure) "; Secure" else ""

  /// The cookie with the secret of a sign-in, only sent to the callback. It is sent with the redirect from the
  /// identity provider, which is a top-level navigation, with SameSite=Lax. It is removed when the patient has signed
  /// in, and otherwise expires.
  private fun signInCookie(session: String, secret: String, maxAge: Duration) =
    "$SIGN_IN_COOKIE_PREFIX$session=$secret; Path=/callback; Max-Age=${maxAge.toSeconds()}; HttpOnly; SameSite=Lax" + if (settings.secure) "; Secure" else ""

  companion object {

    /// The page of the access log, where a patient signs in and is sent back to
    const val LOG_PATH = "/log"

    /// The most events a session has, after which the patient must sign in again, as the event numbers of an entity
    /// are `SMALLINT`
    const val MAX_EVENTS = 30_000
    val SIGN_IN_LIFETIME: Duration = Duration.ofMinutes(10)
    const val SESSION_COOKIE = "portal_session"
    const val SIGN_IN_COOKIE_PREFIX = "portal_signin_"

    private val identifierPattern = Regex("[0-9]{11}")

    /// A sign-in requested, which is never stored, as one of its outcomes always is
    private val SignInRequested: EventType<Void, Void> = EventType.of(
      "Sign-in requested",
      UUID.fromString("51fd2025-cf3d-483e-a3a7-2f0155c6c70d"),
      DataType.none(),
      DataType.none(),
    )
    private val SignInStarted: EventType<Start, Start> = EventType.of(
      "Sign-in started",
      UUID.fromString("b8c9bd87-ce3c-40f2-9e2c-3dfa7607005d"),
      DataType.json(Start::class.java),
    )
    /// The identity provider can't be reached to start a sign-in
    private val SignInUnavailable: EventType<Failure, Failure> = EventType.of(
      "Sign-in unavailable",
      UUID.fromString("319a34f6-6af9-4b0c-9ff3-8735e9c046b6"),
      DataType.json(Failure::class.java),
    )
    /// The patient returned from the identity provider. It is never stored, as one of its outcomes always is.
    private val CallbackReceived: EventType<Callback, Void> = EventType.of(
      "Callback received",
      UUID.fromString("8d6f873e-abe1-4d29-8c11-913325234bc2"),
      DataType.json(Callback::class.java),
      DataType.none(),
    )
    /// The code dispatched to be redeemed by an outbox request. The code and the secret are masked in the event log.
    private val CodeRedemptionRequested: EventType<Callback, Callback> = EventType.of(
      "Code redemption requested",
      UUID.fromString("e8e9fcea-e0ac-4f81-8ef3-47bd6dce1b4e"),
      DataType.json(Callback::class.java),
    )
    /// The response of the identity provider to the token request. It is never stored, as one of its outcomes always is.
    private val TokenReceived: EventType<String, Void> = EventType.of(
      "Token received",
      UUID.fromString("6250ed1f-740b-496f-8177-4d2a1f9646ac"),
      DataType.string(),
      DataType.none(),
    )
    /// The token request failed, e.g. as the identity provider refused the code or couldn't be reached
    private val TokenRequestFailed: EventType<Void, Void> = EventType.of(
      "Token request failed",
      UUID.fromString("c781681d-272b-4336-b8b4-a5fc64238465"),
    )
    private val SignInFailed: EventType<Failure, Failure> = EventType.of(
      "Sign-in failed",
      UUID.fromString("d4f3b905-14da-4c3c-8f03-aebeedc4baf4"),
      DataType.json(Failure::class.java),
    )
    private val UserSignedIn: EventType<SignedIn, SignedIn> = EventType.of(
      "User signed in",
      UUID.fromString("27b9b83e-5452-43c1-9ad9-c157a9451faa"),
      DataType.json(SignedIn::class.java),
    )
    /// The page requested with a session cookie, which is never stored, as one of its outcomes always is
    private val ViewRequested: EventType<Void, Void> = EventType.of(
      "View requested",
      UUID.fromString("271c6b64-2bad-4416-862f-7fce36c68003"),
      DataType.none(),
      DataType.none(),
    )
    /// The access log viewed by the patient signed in, whose log answers the browser
    private val LogViewed: EventType<User, Void> = EventType.of(
      "Log viewed",
      UUID.fromString("19a4adf7-b672-41d7-8601-6a867d46ea00"),
      DataType.json(User::class.java),
      DataType.none(),
    )
    /// The session expired, as told the patient requesting the page
    private val SessionExpired: EventType<Void, Void> = EventType.of(
      "Session expired",
      UUID.fromString("ec54b5d0-10c7-4d5f-8ff4-d067eb890a50"),
    )
    /// The page requested with the cookie of a session which has ended, or of no session
    private val ViewRefused: EventType<Void, Void> = EventType.of(
      "View refused",
      UUID.fromString("064b7f18-e0a7-4ed9-9967-e3fb8f05929d"),
    )
    /// A callback of a session which isn't signing in, e.g. the patient going back to it
    private val CallbackRefused: EventType<Callback, Callback> = EventType.of(
      "Callback refused",
      UUID.fromString("3660ae96-f0af-4345-b91a-bf2d138a4c6e"),
      DataType.json(Callback::class.java),
    )
    private val UserSignedOut: EventType<Void, Void> = EventType.of(
      "User signed out",
      UUID.fromString("8f506070-12c3-4a75-87d2-184f7e1d7890"),
    )

    /// The hash of the token of the session cookie, which is the id of the session
    private val TokenClaimed: EventType<String, String> = EventType.of(
      "Token claimed",
      UUID.fromString("a3185df4-7551-4f71-a7a2-110f0e180ee0"),
      DataType.string(),
    )
    private val Tokens: IdEntityType = IdEntityType.of("Session tokens", UUID.fromString("4d24c59e-083d-4855-8021-c3f196e045ce"), TokenClaimed)

    /// Whether the user is a citizen of Norway, whose subject is their national identity number
    private fun isCitizen(claims: JWTClaimsSet) = claims.subject != null && identifierPattern.matches(claims.subject)

    private fun user(claims: JWTClaimsSet) = User(claims.subject, claims.getClaim("name") as? String)

    /// The session of the cookie of a request, by the hash of its token, or a new one if it has no cookie or the
    /// cookie is of no session
    private fun session(request: HttpRequest<ByteArray>): EntitySelector {
      val token = Cookies.value(request, SESSION_COOKIE)
      return if (token != null) idEvent(TokenClaimed, Secrets.hash(token), EntitySelector.newEntity()) else EntitySelector.newEntity()
    }

    private fun callback(request: HttpRequest<ByteArray>): Validated<Callback> {
      val query = try {
        Form.parse(request.uri().rawQuery)
      } catch (_: IllegalArgumentException) {
        return Validated.invalid("The response of the identity provider is invalid")
      }
      val state = query["state"]
      if (state == null || runCatching { UUID.fromString(state) }.isFailure)
        return Validated.invalid("The response of the identity provider is invalid")
      return Validated.valid(Callback(state, query["code"], query["error"], Cookies.value(request, SIGN_IN_COOKIE_PREFIX + state)))
    }
  }
}
