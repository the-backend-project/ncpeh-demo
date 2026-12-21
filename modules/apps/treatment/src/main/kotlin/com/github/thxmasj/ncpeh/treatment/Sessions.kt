package com.github.thxmasj.ncpeh.treatment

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
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.HttpInbox.Request
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest
import com.github.thxmasj.backend.http.inbox.OpenIdConnectClient
import com.github.thxmasj.backend.http.inbox.Secrets
import com.github.thxmasj.backend.http.outbox.HttpClient
import com.github.thxmasj.backend.http.outbox.HttpOutbox
import com.github.thxmasj.backend.transport.outbox.AtMostOnceDispatcher
import com.github.thxmasj.backend.transport.outbox.DispatchContext
import com.github.thxmasj.ncpeh.treatment.Lookups.Companion.LookupStarted
import com.github.thxmasj.ncpeh.treatment.Replies.ReplyCreated
import com.github.thxmasj.ncpeh.treatment.Replies.html
import com.github.thxmasj.ncpeh.treatment.Replies.redirect
import com.github.thxmasj.ncpeh.treatment.Replies.withCookie
import com.nimbusds.jwt.JWTClaimsSet
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.Optional
import java.util.UUID
import reactor.core.publisher.Mono

/// The sessions of the doctors, an entity type, `Doctor session`, whose events are what a doctor did: signing in with
/// the identity provider, looking up patients and signing out.
///
/// ```
/// Begin --Sign-in started--> SigningIn --Code redemption requested--> Redeeming --User signed in--> SignedIn
///       --Sign-in unavailable--> Failed --Sign-in failed--> Failed              --Sign-in failed--> Failed
///                                                                               --Token request failed--> Failed
/// SignedIn --Page viewed--> SignedIn
///          --Patient looked up--> SignedIn, starting a Patient summary lookup, which answers the browser
///          --Session expired--> Expired
///          --User signed out--> SignedOut
/// ```
///
/// A doctor signs in by the authorization code flow of OpenID Connect with PKCE. Someone whose subject is a Norwegian
/// national identity number is a citizen, signed in by the eID for the citizen portal, and is refused. The secret of a sign-in, of which the
/// PKCE verifier and the nonce are derived, is kept in a cookie of the browser only sent to the callback, and only its
/// hash and nonce in the event log. The code the doctor returns with is redeemed by an at-most-once outbox request, as
/// a code can be redeemed only once, whose response the session verifies the ID token of. A doctor signed in has a
/// session cookie with a token, the hash of which identifies the session.
internal class Sessions(
  private val provider: OpenIdConnectClient,
  private val lookups: Lookups,
  private val settings: Settings,
  forwarder: HttpClient,
) {

  /// What the sessions need of the configuration
  ///
  /// @param secure whether the cookies are only sent over HTTPS
  data class Settings(val role: String, val organisation: String?, val sessionLifetime: Duration, val secure: Boolean)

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

  /// A doctor signed in with the identity provider, as told by the claims of the ID token
  @JvmRecord
  data class User(val issuer: String?, val subject: String, val name: String?) {
    val displayName: String get() = name ?: subject
  }

  /// A page requested by a browser with a session cookie
  ///
  /// @param identifier the identifier of the patient looked up, or null for none
  /// @param emergency  whether the doctor is treating an emergency
  @JvmRecord
  data class View(val path: String, val identifier: String?, val emergency: Boolean)

  /// A sign-in started
  ///
  /// @param secret           the secret the PKCE verifier and the nonce are derived from, kept in the browser, which
  ///                         is null in the event log
  /// @param secretHash       the hash of the secret, by which the callback is found to be of the browser the sign-in
  ///                         was started in
  /// @param nonce            the nonce of the secret, which the ID token must have
  /// @param authorizationUrl where the doctor signs in, with the entity id of the session as state
  @JvmRecord
  data class Start(val secret: String?, val secretHash: String, val nonce: String, val authorizationUrl: URI) {
    /// The sign-in as stored, without the secret
    fun stored() = Start(null, secretHash, nonce, authorizationUrl)

    /// Whether the secret of the cookie is the one of the sign-in, by its hash
    fun isSecret(cookieSecret: String?) = cookieSecret != null && Secrets.matches(Secrets.hash(cookieSecret), secretHash)
  }

  /// The doctor returning from the identity provider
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

  /// A doctor signed in
  ///
  /// @param expiresAt when the session expires, in seconds since the epoch
  @JvmRecord
  data class SignedIn(val user: User, val expiresAt: Long)

  /// A sign-in which failed, e.g. as the doctor cancelled at the identity provider
  ///
  /// @param status the status code of the page telling the doctor
  @JvmRecord
  data class Failure(val error: String, val description: String, val status: Int)

  /// A patient looked up by a doctor
  @JvmRecord
  data class LookedUp(val view: View, val user: User)

  /// A request not of a session
  @JvmRecord
  data class ResourceRequest(val method: String, val path: String, val signedIn: Boolean)

  /// The sessions of the doctors
  val entityType: EntityType = EntityType.of("Doctor session", UUID.fromString("3f1c8f5e-6fd4-4073-ad43-22b2fde8c2ae")) { transitions() }

  /// A request not of a session, e.g. the start page or the health check, which is not stored
  private val resource: EntityType = EntityType.of("Resource", UUID.fromString("54c6b19b-c066-4425-a553-1810cda595f8")) { resourceTransitions() }

  private val tokenRequests: AtMostOnceDispatcher<Redemption, HttpRequest<String>>

  val inbox: HttpInbox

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
      .build("Token request", UUID.fromString("a5092e56-916f-4762-823e-04d76a5bcb12"))
    tokenRequests = AtMostOnceDispatcher.reactive(tokenRequest) { _, r: Redemption -> provider.tokenRequest(r.code, r.secret) }

    // The doctor returning from the identity provider, with the session as state. The code and the cookie with the
    // secret of the sign-in, which every cookie is, are masked.
    val callbackRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/callback" }
      .contentParser(::callback)
      .masking(Masking.queryParameters("code").andResponseBody())
      .process(CallbackReceived, entityType, { r -> r.body() }) { _, callback -> HttpInboxRequest.entityId(callback.state) }
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Callback request", UUID.fromString("e93930a4-5d2d-44b8-bcd2-154c2f006928"))
    // A doctor signing in, in a new session
    val signInRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/signin" }
      .noContent()
      .masking(Masking.responseBody())
      .process(SignInRequested, entityType, HttpInboxRequest.newEntity())
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Sign-in request", UUID.fromString("3e577fca-ec85-45a6-8f49-58ca8fe58092"))
    val signOutRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.POST && m.uri().path == "/signout" }
      .noContent()
      .masking(Masking.responseBody())
      .process(UserSignedOut, entityType) { m, _ -> Validated.valid(session(m)) }
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Sign-out request", UUID.fromString("a3b9db1d-8a58-4b32-9bbd-0d4e926cf26d"))
    // A page requested with a session cookie. The identifier of the patient is masked in the event log of the
    // request, and is kept in the events of the session and the lookup only, and the page, which may be the summary,
    // is not kept at all.
    val viewRequest = HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path in setOf("/", "/summary") && Cookies.value(m, SESSION_COOKIE) != null }
      .contentParser(::view)
      .masking(Masking.queryParameters("identifier").andResponseBody())
      .process(ViewRequested, entityType, { r -> r.body() }) { m, _ -> Validated.valid(session(m)) }
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("View request", UUID.fromString("25a9b369-664d-494f-b149-c55b9236f00e"))
    // Any other request, e.g. the start page, the health check, or a lookup without a session
    val resourceRequest = HttpInboxRequest
      .matching { _ -> true }
      .contentParser { m -> Validated.valid(ResourceRequest(m.method().name, m.uri().path, Cookies.value(m, SESSION_COOKIE) != null)) }
      .notStored()
      .process(ResourceRequested, resource, { r -> r.body() }, HttpInboxRequest.newEntity())
      .response(ReplyCreated) { c -> Replies.response(c.input(), c.correlationId()) }
      .build("Resource request", UUID.fromString("e63f7fe9-624e-4713-8901-f4838ffe6c2f"))
    // In the order they are matched in, as the first matching one takes a request
    inbox = HttpInbox.of(listOf(callbackRequest, signInRequest, signOutRequest, viewRequest, resourceRequest))
  }

  private fun resourceTransitions(): Map<State, List<TransitionModel<*, *>>> = mapOf(
    Begin to listOf(
      onEvent(ResourceRequested).to(ResourceServed)
        .assembleInput()
        .trigger(ReplyCreated).with(::resource).on(Request).identifiedBy(entityIdFromSession())
        .output { d -> d.t1() },
    ),
    ResourceServed to listOf(),
  )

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
          // The eID stub signs in the citizens of Norway too, for the citizen portal, by their national identity numbers
          .`when` { isCitizen(it.t1().get()) }.then(signInFailed) { _ ->
            Failure("access_denied", "Only doctors can sign in here. Please sign in as one of the doctors of the eID.", 403)
          }
          .otherwise(
            onEvent(UserSignedIn).to(States.SignedIn)
              // The token of the session cookie, of which only the hash is the id of the session
              .assemble { c -> tuple(c.input(), Secrets.generate(), c.entityId(), c.log().entityId()) }
              .trigger(TokenClaimed).with { d -> Secrets.hash(d.t2()) }.on(Tokens).identifiedBy { d -> newEntityId(d.t3()) }
              .trigger(ReplyCreated).with { d ->
                redirect("/", sessionCookie(d.t1().t2(), settings.sessionLifetime), signInCookie(d.t1().t4().toString(), "", Duration.ZERO))
              }
              .on(Request).identifiedBy(entityIdFromSession())
              .output { d -> d.t1().t1().t1() },
          ) { d -> SignedIn(user(d.t1().get()), d.t2() + settings.sessionLifetime.toSeconds()) },
        onEvent(TokenRequestFailed).to(States.Failed)
          .assembleInput()
          .trigger(ReplyCreated).with { _ -> html(502, Pages.message(null, "Sign-in failed", "The sign-in with the identity provider failed. Please try again.")) }
          .on(Request).identifiedBy(entityIdFromSession())
          .output(),
      ),
      States.SignedIn to listOf(
        onEvent(ViewRequested).to(States.SignedIn)
          .assemble { c -> tuple(c.input(), c.log().one(UserSignedIn), c.timestamp().toEpochSecond(), c.log().lastEventNumber()) }
          .`when` { it.t3() >= it.t2().expiresAt || it.t4() >= MAX_EVENTS }.then(
            onEvent(SessionExpired).to(States.Expired)
              .assembleInput()
              .trigger(ReplyCreated).with { _ -> ended() }
              .on(Request).identifiedBy(entityIdFromSession())
              .output { d -> d.t1() },
          ) { it.t1() }
          .`when` { it.t1().path == "/summary" && it.t1().identifier != null }.then(lookedUp()) { LookedUp(it.t1(), it.t2().user) }
          .otherwise(
            onEvent(PageViewed).to(States.SignedIn)
              .assemble { c -> tuple(c.input(), c.log().one(UserSignedIn).user) }
              .trigger(ReplyCreated).with { d -> page(d.t1(), d.t2()) }
              .on(Request).identifiedBy(entityIdFromSession())
              .output { d -> d.t1().t1() },
          ) { it.t1() },
        signedOut(),
        callbackRefused(),
      ),
      States.SignedOut to ended(States.SignedOut),
      States.Expired to ended(States.Expired),
      States.Refused to ended(States.Refused),
      States.Failed to listOf(callbackRefused(), signedOut()),
    )
  }

  /// A patient looked up, which starts a lookup in the session of the browser's request, which it answers
  private fun lookedUp(): TransitionModel<LookedUp, View> =
    onEvent(PatientLookedUp).to(States.SignedIn)
      .assembleInput()
      .trigger(LookupStarted).with { d ->
        Lookups.Lookup(
          identifier = d.view.identifier!!,
          purpose = if (d.view.emergency) "ETREAT" else "TREAT",
          professional = d.user.subject,
          name = d.user.displayName,
          role = settings.role,
          organisation = settings.organisation,
        )
      }
      .on(lookups.entityType).identifiedBy(newEntityId())
      .output { d -> d.t1().view }

  /// A page of a doctor signed in: the lookup form, or the form again with an error for an identifier which isn't one
  private fun page(view: View, user: User): Reply = when (view.path) {
    "/summary" -> html(400, Pages.home(user.displayName, "A Norwegian national identity number or D number has 11 digits.", null))
    else -> html(200, Pages.home(user.displayName))
  }

  /// A session which has ended refuses the pages requested with its cookie, and is signed out of again
  private fun ended(state: State): List<TransitionModel<*, *>> = listOf(refused(state), signedOut(), callbackRefused())

  private fun refused(state: State): TransitionModel<View, Void> =
    onEvent(ViewRequested).to(state)
      .assembleInput()
      .otherwise(
        onEvent(ViewRefused).to(state)
          .assembleInput()
          .trigger(ReplyCreated).with { _ -> ended() }
          .on(Request).identifiedBy(entityIdFromSession())
          .output { d -> d.t1() },
      ) { it }

  private fun signedOut(): TransitionModel<Void, Void> =
    onEvent(UserSignedOut).to(States.SignedOut)
      .assembleInput()
      .trigger(ReplyCreated).with { _ -> redirect("/", sessionCookie("", Duration.ZERO)) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output()

  private fun callbackRefused(): TransitionModel<Callback, Void> =
    onEvent(CallbackReceived).toSelf()
      .assembleInput()
      .otherwise(
        onEvent(CallbackRefused).toSelf()
          .assembleInput()
          .trigger(ReplyCreated).with { _ -> html(400, Pages.message(null, "Sign-in failed", "The sign-in has already been used. Please sign in again.")) }
          .on(Request).identifiedBy(entityIdFromSession())
          .output { d -> d.t1() }.masked(Callback::stored),
      ) { it }

  private fun signInFailed(eventType: EventType<Failure, Failure> = SignInFailed): TransitionModel<Failure, Failure> =
    onEvent(eventType).to(States.Failed)
      .assembleInput()
      .trigger(ReplyCreated).with { f -> html(f.status, Pages.message(null, "Sign-in failed", f.description)) }
      .on(Request).identifiedBy(entityIdFromSession())
      .output { d -> d.t1() }

  /// The session cookie removed, and the start page requested again
  private fun ended(): Reply = redirect("/", sessionCookie("", Duration.ZERO))

  /// A request not of a session: the start page, the health check, a page which needs a session, or not found
  private fun resource(request: ResourceRequest): Reply {
    val get = request.method == "GET"
    return when (request.path) {
      "/health" -> if (get) Replies.text(200, "OK") else Replies.methodNotAllowed("GET")
      "/" -> if (get) html(200, Pages.start()) else Replies.methodNotAllowed("GET")
      "/summary" -> if (get) redirect("/") else Replies.methodNotAllowed("GET")
      else -> Replies.text(404, "Not Found\n")
    }
  }

  /// The cookie with the token of the session, sent with every page
  private fun sessionCookie(token: String, maxAge: Duration) =
    "$SESSION_COOKIE=$token; Path=/; Max-Age=${maxAge.toSeconds()}; HttpOnly; SameSite=Lax" + if (settings.secure) "; Secure" else ""

  /// The cookie with the secret of a sign-in, only sent to the callback. It is sent with the redirect from the
  /// identity provider, which is a top-level navigation, with SameSite=Lax. It is removed when the doctor has signed
  /// in, and otherwise expires.
  private fun signInCookie(session: String, secret: String, maxAge: Duration) =
    "$SIGN_IN_COOKIE_PREFIX$session=$secret; Path=/callback; Max-Age=${maxAge.toSeconds()}; HttpOnly; SameSite=Lax" + if (settings.secure) "; Secure" else ""

  companion object {

    /// The most events a session has, after which the doctor must sign in again, as the event numbers of an entity
    /// are `SMALLINT`
    const val MAX_EVENTS = 30_000
    val SIGN_IN_LIFETIME: Duration = Duration.ofMinutes(10)
    const val SESSION_COOKIE = "treatment_session"
    const val SIGN_IN_COOKIE_PREFIX = "treatment_signin_"

    private val ResourceServed: State = State.of("Served")

    private val identifierPattern = Regex("[0-9]{11}")

    /// A sign-in requested, which is never stored, as one of its outcomes always is
    private val SignInRequested: EventType<Void, Void> = EventType.of(
      "Sign-in requested",
      UUID.fromString("b79f994a-8dda-440a-8744-d06323c72e47"),
      DataType.none(),
      DataType.none(),
    )
    private val SignInStarted: EventType<Start, Start> = EventType.of(
      "Sign-in started",
      UUID.fromString("4cb407f2-4971-4d25-988d-2052c154e51c"),
      DataType.json(Start::class.java),
    )
    /// The identity provider can't be reached to start a sign-in
    private val SignInUnavailable: EventType<Failure, Failure> = EventType.of(
      "Sign-in unavailable",
      UUID.fromString("427d7e1a-b44d-4b8a-b5fb-f52cf0956d26"),
      DataType.json(Failure::class.java),
    )
    /// The doctor returned from the identity provider. It is never stored, as one of its outcomes always is.
    private val CallbackReceived: EventType<Callback, Void> = EventType.of(
      "Callback received",
      UUID.fromString("c3871fb0-ef2f-49fd-adb9-5ecce379d6fa"),
      DataType.json(Callback::class.java),
      DataType.none(),
    )
    /// The code dispatched to be redeemed by an outbox request. The code and the secret are masked in the event log.
    private val CodeRedemptionRequested: EventType<Callback, Callback> = EventType.of(
      "Code redemption requested",
      UUID.fromString("67eadb73-b184-496b-8205-c62eeaa69dab"),
      DataType.json(Callback::class.java),
    )
    /// The response of the identity provider to the token request. It is never stored, as one of its outcomes always is.
    private val TokenReceived: EventType<String, Void> = EventType.of(
      "Token received",
      UUID.fromString("dcf88357-9052-479f-a854-b1ab5b04c5a1"),
      DataType.string(),
      DataType.none(),
    )
    /// The token request failed, e.g. as the identity provider refused the code or couldn't be reached
    private val TokenRequestFailed: EventType<Void, Void> = EventType.of(
      "Token request failed",
      UUID.fromString("8be8a5d5-a911-4151-9741-eedd7f15d7ff"),
    )
    private val SignInFailed: EventType<Failure, Failure> = EventType.of(
      "Sign-in failed",
      UUID.fromString("ddb70980-5e45-4b19-bdd7-164d05a0eb30"),
      DataType.json(Failure::class.java),
    )
    private val UserSignedIn: EventType<SignedIn, SignedIn> = EventType.of(
      "User signed in",
      UUID.fromString("ffcca159-17ef-4329-a43e-7f7e5b3ea729"),
      DataType.json(SignedIn::class.java),
    )
    /// A page requested with a session cookie, which is never stored, as one of its outcomes always is
    private val ViewRequested: EventType<View, Void> = EventType.of(
      "View requested",
      UUID.fromString("0cd1a24c-6f62-4182-be6a-b45919c8bd8c"),
      DataType.json(View::class.java),
      DataType.none(),
    )
    private val PageViewed: EventType<View, View> = EventType.of(
      "Page viewed",
      UUID.fromString("82897769-f134-4b88-977f-0d38ca8e3f9f"),
      DataType.json(View::class.java),
    )
    /// A patient looked up by the doctor, whose lookup answers the browser
    private val PatientLookedUp: EventType<LookedUp, View> = EventType.of(
      "Patient looked up",
      UUID.fromString("34d7708a-28d0-4bc4-b7fd-dbe2eb2c8419"),
      DataType.json(LookedUp::class.java),
      DataType.json(View::class.java),
    )
    /// The session expired, as told the doctor requesting the page
    private val SessionExpired: EventType<View, View> = EventType.of(
      "Session expired",
      UUID.fromString("639372e7-bf72-4e88-bce2-d137954efaa7"),
      DataType.json(View::class.java),
    )
    /// A page requested with the cookie of a session which has ended, or of no session
    private val ViewRefused: EventType<View, View> = EventType.of(
      "View refused",
      UUID.fromString("e5fe66e6-ec2c-44d1-b311-c5cd2ac0fe2c"),
      DataType.json(View::class.java),
    )
    /// A callback of a session which isn't signing in, e.g. the doctor going back to it
    private val CallbackRefused: EventType<Callback, Callback> = EventType.of(
      "Callback refused",
      UUID.fromString("cc2612d4-982d-4953-9ea5-2360bad2c77f"),
      DataType.json(Callback::class.java),
    )
    private val UserSignedOut: EventType<Void, Void> = EventType.of(
      "User signed out",
      UUID.fromString("da6a07f5-f1d2-4aa8-9161-b73b2e6a834c"),
    )
    /// Not stored, so a resource is an entity of the session only
    private val ResourceRequested: EventType.NotStored<ResourceRequest, ResourceRequest> = EventType.notStored(
      "Resource requested",
      UUID.fromString("e4678e9f-dd12-44a8-b44e-7766b376da8b"),
      DataType.json(ResourceRequest::class.java),
    )

    /// The hash of the token of the session cookie, which is the id of the session
    private val TokenClaimed: EventType<String, String> = EventType.of(
      "Token claimed",
      UUID.fromString("d3652bf7-ad87-4f0b-afe8-4ac17fcfd57b"),
      DataType.string(),
    )
    private val Tokens: IdEntityType = IdEntityType.of("Session tokens", UUID.fromString("d94114bf-fb75-4fe5-8210-f8a05a1c10a4"), TokenClaimed)

    /// Whether the user is a citizen of Norway, whose subject is their national identity number, not a doctor
    private fun isCitizen(claims: JWTClaimsSet) = claims.subject != null && identifierPattern.matches(claims.subject)

    private fun user(claims: JWTClaimsSet) =
      User(claims.issuer, claims.subject, claims.getClaim("name") as? String)

    /// The session of the cookie of a request, by the hash of its token, or a new one if it has no cookie or the
    /// cookie is of no session
    private fun session(request: HttpRequest<ByteArray>): EntitySelector {
      val token = Cookies.value(request, SESSION_COOKIE)
      return if (token != null) idEvent(TokenClaimed, Secrets.hash(token), EntitySelector.newEntity()) else EntitySelector.newEntity()
    }

    /// The page requested, with the identifier of the patient, if the query has one which is 11 digits
    private fun view(request: HttpRequest<ByteArray>): Validated<View> {
      val query = try {
        Form.parse(request.uri().rawQuery)
      } catch (_: IllegalArgumentException) {
        emptyMap()
      }
      val identifier = query["identifier"]?.trim()?.takeIf { identifierPattern.matches(it) }
      return Validated.valid(View(request.uri().path, identifier, query["emergency"] != null))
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
