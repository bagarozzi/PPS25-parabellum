package it.unibo.parabellum
package server

import protocol.{AccountCredentials, AccountRules, ClusterStatusSnapshot, DirectMessage, FriendsSnapshot, LoginReply, MatchIds, MatchInvitePayload, MatchStatusSnapshot, MatchUpdate, Protocol, SendChat, SendMessagePayload, ShotRejected, SubmitShot}
import upickle.default.{read, write}
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ClassicActorSystemProvider
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import org.apache.pekko.http.scaladsl.model.ws.{BinaryMessage, Message, TextMessage}
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.OverflowStrategy
import org.apache.pekko.stream.scaladsl.{Flow, Sink}
import org.apache.pekko.stream.typed.scaladsl.ActorSource
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

/**
 * The door of the server: what the clients can ask over HTTP.
 *
 *  - `GET  /health`: tells that the node is alive;
 *  - `POST /register`, with the JSON of an `AccountCredentials`: creates an account;
 *  - `POST /login`, with the JSON of an `AccountCredentials`: gives a token, in a `LoginReply`;
 *  - `GET  /friends`, with `Authorization: Bearer <token>`: gives the user's `FriendsSnapshot`;
 *  - `POST /friends/requests/{username}`, with `Authorization: Bearer <token>`: sends a friend request;
 *  - `POST /friends/requests/{username}/accept` and `/decline`, with `Authorization: Bearer <token>`: answers an incoming request;
 *  - `POST /matches/{id}?players=anna,luca&soldiers=2`: starts a match, with the header `Authorization: Bearer <token>`.
 *    The players have to be existing accounts, and the user of the token has to be one of them;
 *  - `GET  /matches/{id}/play?token=<token>` as a WebSocket: follows a match and plays it as the user of the token.
 *    The first message is the current state of the match, then comes every update, as the JSON of the
 *    messages of the protocol. The client sends its shots as `SubmitShot`; a shot that is not accepted
 *    is answered with `ShotRejected`.
 *
 * Who plays is always decided by the token, never by what the client says. The token travels in the clear
 * if the connection is not protected: use HTTPS before using the server for real.
 */
object Gateway:

  private val OutboxSize = 64
  private val TextTimeout = 3.seconds

  def routes(
      matches: MatchService,
      accounts: AccountService,
      tokens: Tokens,
      cluster: ClusterInspector = ClusterInspector.Local
  )(using system: ClassicActorSystemProvider): Route =
    given ExecutionContext = system.classicSystem.dispatcher

    concat(
      path("health") {
        get {
          if cluster.isHealthy then complete("ok")
          else complete(StatusCodes.ServiceUnavailable, "cluster node is not ready")
        }
      },
      path("cluster" / "status") {
        get {
          val reply = write(cluster.status())
          complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, reply)))
        }
      },
      path("register") {
        post {
          entity(as[String]) { body =>
            register(accounts, body)
          }
        }
      },
      path("login") {
        post {
          entity(as[String]) { body =>
            login(accounts, tokens, body)
          }
        }
      },
      pathPrefix("friends") {
        authenticated(tokens) { user =>
          concat(
            pathEndOrSingleSlash {
              get {
                onSuccess(accounts.friends(user)) { snapshot =>
                  val reply = write(snapshot)
                  complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, reply)))
                }
              }
            },
            pathPrefix("requests" / Segment) { rawTarget =>
              val target = AccountRules.normalize(rawTarget)
              if !AccountRules.isValidUsername(target) then complete(StatusCodes.BadRequest, AccountRules.UsernameRule)
              else
                concat(
                  pathEndOrSingleSlash {
                    post {
                      friendAction(accounts.sendFriendRequest(user, target), "friend request sent")
                    }
                  },
                  path("accept") {
                    post {
                      friendAction(accounts.acceptFriendRequest(user, target), "friend request accepted")
                    }
                  },
                  path("decline") {
                    post {
                      friendAction(accounts.declineFriendRequest(user, target), "friend request declined")
                    }
                  }
                )
            },
            path(Segment / "messages") { rawFriend =>
              val friend = AccountRules.normalize(rawFriend)
              if !AccountRules.isValidUsername(friend) then complete(StatusCodes.BadRequest, AccountRules.UsernameRule)
              else
                concat(
                  get {
                    onSuccess(accounts.chatHistory(user, friend)) { history =>
                      val reply = write(history)
                      complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, reply)))
                    }
                  },
                  post {
                    entity(as[String]) { body =>
                      Try(read[SendMessagePayload](body)).toOption match
                        case None => complete(StatusCodes.BadRequest, "the body has to be a JSON object with a text field")
                        case Some(payload) =>
                          onSuccess(accounts.sendDirectMessage(user, friend, payload.text)) {
                            case Right(dm) =>
                              val reply = write(dm)
                              complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, reply)))
                            case Left(reason) => complete(StatusCodes.Conflict, reason)
                          }
                    }
                  }
                )
            },
            path(Segment / "invite") { rawFriend =>
              val friend = AccountRules.normalize(rawFriend)
              if !AccountRules.isValidUsername(friend) then complete(StatusCodes.BadRequest, AccountRules.UsernameRule)
              else
                post {
                  entity(as[String]) { body =>
                    Try(read[MatchInvitePayload](body)).toOption match
                      case None => complete(StatusCodes.BadRequest, "the body has to be a JSON object with a matchId field")
                      case Some(payload) =>
                        friendAction(accounts.inviteToMatch(user, friend, payload.matchId), "invite sent")
                  }
                }
            }
          )
        }
      },
      path("events") {
        parameter("token") { token =>
          tokens.verify(token) match
            case None => complete(StatusCodes.Unauthorized, "the token is not valid or has expired")
            case Some(user) =>
              extractWebSocketUpgrade { upgrade =>
                complete(upgrade.handleMessages(userEventsFlow(accounts, user)))
              }
        }
      },
      pathPrefix("matches" / Segment) { matchId =>
        validate(MatchIds.isValid(matchId), MatchIds.Rule) {
          concat(
            pathEndOrSingleSlash {
              concat(
                get {
                  authenticated(tokens) { _ =>
                    onSuccess(matches.snapshot(matchId)) { reply =>
                      val parsedSnapshot = reply.update
                        .flatMap(json => Protocol.decodeServerMessage(json).toOption)
                        .collect { case MatchUpdate(snapshot) => snapshot }
                      val status = MatchStatusSnapshot(
                        matchId = matchId,
                        hostNode = reply.node,
                        started = parsedSnapshot.isDefined,
                        snapshot = parsedSnapshot
                      )
                      complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, write(status))))
                    }
                  }
                },
                post {
                  authenticated(tokens) { creator =>
                    parameters("players", "soldiers") { (players, soldiers) =>
                      startMatch(matches, accounts, matchId, creator, players, soldiers)
                    }
                  }
                }
              )
            },
            path("play") {
              parameter("token") { token =>
                tokens.verify(token) match
                  case None => complete(StatusCodes.Unauthorized, "the token is not valid or has expired")
                  case Some(player) =>
                    // the flow is created only for a real WebSocket request: it follows the match
                    extractWebSocketUpgrade { upgrade =>
                      complete(upgrade.handleMessages(playFlow(matches, matchId, player)))
                    }
              }
            }
          )
        }
      }
    )

  /** Runs the route only for a request that carries a valid token, and tells it who the token is for. */
  private def authenticated(tokens: Tokens)(inner: String => Route): Route =
    optionalHeaderValueByName("Authorization") { header =>
      val username = header
        .collect { case value if value.startsWith("Bearer ") => value.stripPrefix("Bearer ").trim }
        .flatMap(tokens.verify)
      username match
        case Some(user) => inner(user)
        case None => complete(StatusCodes.Unauthorized, "a valid token is needed")
    }

  private def credentialsOf(body: String): Either[String, AccountCredentials] =
    Try(read[AccountCredentials](body)).toEither.left.map(_ => "the body has to be a JSON object with a username and a password")

  private def register(accounts: AccountService, body: String)(using ExecutionContext): Route =
    credentialsOf(body) match
      case Left(message) => complete(StatusCodes.BadRequest, message)
      case Right(credentials) =>
        val username = AccountRules.normalize(credentials.username)
        if !AccountRules.isValidUsername(username) then complete(StatusCodes.BadRequest, AccountRules.UsernameRule)
        else if !AccountRules.isValidPassword(credentials.password) then complete(StatusCodes.BadRequest, AccountRules.PasswordRule)
        else
          onSuccess(accounts.register(username, credentials.password)) { created =>
            if created then complete(StatusCodes.Created, "account created")
            else complete(StatusCodes.Conflict, "that username is already taken")
          }

  private def login(accounts: AccountService, tokens: Tokens, body: String)(using ExecutionContext): Route =
    credentialsOf(body) match
      case Left(message) => complete(StatusCodes.BadRequest, message)
      case Right(credentials) =>
        val username = AccountRules.normalize(credentials.username)
        onSuccess(accounts.authenticate(username, credentials.password)) { authenticated =>
          if authenticated then
            val reply = write(LoginReply(tokens.issue(username)))
            complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, reply)))
          else complete(StatusCodes.Unauthorized, "wrong username or password")
        }

  private def friendAction(result: Future[Either[String, Unit]], okMessage: String)(using ExecutionContext): Route =
    onSuccess(result) {
      case Right(_) => complete(StatusCodes.OK, okMessage)
      case Left(reason) => complete(StatusCodes.Conflict, reason)
    }

  private def startMatch(matches: MatchService, accounts: AccountService, matchId: String, creator: String, players: String, soldiers: String)(using ExecutionContext): Route =
    val names = players.split(",").toSeq.map(AccountRules.normalize).filter(_.nonEmpty)
    soldiers.toIntOption match
      case None => complete(StatusCodes.BadRequest, "soldiers has to be a number")
      // a user starts matches for himself and others, never only for others
      case Some(_) if !names.contains(creator) => complete(StatusCodes.Forbidden, "you can only start a match that you play")
      case Some(count) =>
        // a match is played by people who have an account: a mistyped name would leave the match waiting for nobody
        val started: Future[MatchEntity.CommandResult] =
          Future
            .traverse(names)(name => accounts.exists(name).map(name -> _))
            .flatMap: checks =>
              checks.collectFirst { case (name, false) => name } match
                case Some(unknown) => Future.successful(MatchEntity.CommandResult.refused(s"there is no account called $unknown"))
                case None => matches.start(matchId, names, count)
        onSuccess(started) { result =>
          result.refusal match
            case None => complete(StatusCodes.OK, "started")
            case Some(reason) => complete(StatusCodes.Conflict, reason)
        }

  /**
   * The conversation with a client.
   *
   * The client receives the JSON of what the match publishes, and the answers to its shots, through
   * one outbox: when it is slow, the oldest messages are dropped, which is harmless because every
   * update describes the whole match.
   */
  private def playFlow(matches: MatchService, matchId: String, player: String)(using system: ClassicActorSystemProvider): Flow[Message, Message, Any] =
    given ExecutionContext = system.classicSystem.dispatcher

    val (outbox, outgoing) = ActorSource
      .actorRef[String](PartialFunction.empty, PartialFunction.empty, OutboxSize, OverflowStrategy.dropHead)
      .preMaterialize()

    def reject(reason: String): Unit = outbox ! Protocol.encode(ShotRejected(reason))

    def handle(text: String): Unit =
      Protocol.decodeClientMessage(text) match
        case Left(error) => reject(error)
        case Right(SubmitShot(expression, direction)) =>
          matches.shoot(matchId, player, expression, direction).onComplete:
            case Success(result) => result.refusal.foreach(reject)
            case Failure(_) => reject("the match does not answer")
        case Right(SendChat(chatText)) =>
          val trimmed = chatText.trim
          if trimmed.nonEmpty then matches.say(matchId, player, trimmed)

    def textOf(message: Message): Future[Option[String]] = message match
      case text: TextMessage => text.toStrict(TextTimeout).map(strict => Some(strict.text))
      case binary: BinaryMessage => binary.dataStream.runWith(Sink.ignore).map(_ => None)

    val incoming = Flow[Message]
      .mapAsync(1)(textOf)
      .collect { case Some(text) => text }
      .to(Sink.foreach(handle))

    matches.follow(matchId, outbox)
    // who arrives while the match is being played gets its current state at once; if it has not started, he is told
    matches.snapshot(matchId).foreach: reply =>
      reply.update match
        case Some(json) => outbox ! json
        case None => reject("this match has not started yet")

    Flow
      .fromSinkAndSourceCoupled(incoming, outgoing.map(json => TextMessage(json): Message))
      .watchTermination() { (_, done) =>
        done.onComplete(_ => matches.unfollow(matchId, outbox))
        NotUsed
      }

  /** Pushes real-time `UserEvent` notifications (friend requests, direct messages) to a logged-in client. */
  private def userEventsFlow(accounts: AccountService, user: String)(using system: ClassicActorSystemProvider): Flow[Message, Message, Any] =
    given ExecutionContext = system.classicSystem.dispatcher

    val (outbox, outgoing) = ActorSource
      .actorRef[String](PartialFunction.empty, PartialFunction.empty, OutboxSize, OverflowStrategy.dropHead)
      .preMaterialize()

    val incoming = Sink.ignore
    accounts.follow(user, outbox)

    Flow
      .fromSinkAndSourceCoupled(incoming, outgoing.map(json => TextMessage(json): Message))
      .watchTermination() { (_, done) =>
        done.onComplete(_ => accounts.unfollow(user, outbox))
        NotUsed
      }
