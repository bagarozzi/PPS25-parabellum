package it.unibo.parabellum
package server

import protocol.{AccountCredentials, AccountRules, LoginReply, MatchIds, MatchInvitePayload, MatchStatusSnapshot, MatchUpdate, Protocol, SendChat, SendMessagePayload, ShotRejected, SubmitShot}
import upickle.default.{Writer, read, write}
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ClassicActorSystemProvider
import org.apache.pekko.actor.typed.ActorRef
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

/** HTTP REST & WebSocket gateway for accounts, social features, match lifecycle, and cluster health. */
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
      path("health")(get {
        if cluster.isHealthy then complete("ok")
        else complete(StatusCodes.ServiceUnavailable, "cluster node is not ready")
      }),
      path("cluster" / "status")(get(jsonOk(cluster.status()))),
      path("register")(post(entity(as[String])(register(accounts, _)))),
      path("login")(post(entity(as[String])(login(accounts, tokens, _)))),
      pathPrefix("friends") {
        authenticated(tokens) { user =>
          concat(
            pathEndOrSingleSlash(get(onSuccess(accounts.friends(user))(jsonOk(_)))),
            pathPrefix("requests" / Segment) { rawTarget =>
              validUser(rawTarget) { target =>
                concat(
                  pathEndOrSingleSlash(post(friendAction(accounts.sendFriendRequest(user, target), "friend request sent"))),
                  path("accept")(post(friendAction(accounts.acceptFriendRequest(user, target), "friend request accepted"))),
                  path("decline")(post(friendAction(accounts.declineFriendRequest(user, target), "friend request declined")))
                )
              }
            },
            path(Segment / "messages") { rawFriend =>
              validUser(rawFriend) { friend =>
                concat(
                  get(onSuccess(accounts.chatHistory(user, friend))(jsonOk(_))),
                  post(entity(as[String]) { body =>
                    Try(read[SendMessagePayload](body)).toOption match
                      case None => complete(StatusCodes.BadRequest, "the body has to be a JSON object with a text field")
                      case Some(payload) =>
                        onSuccess(accounts.sendDirectMessage(user, friend, payload.text)) {
                          case Right(dm)    => jsonOk(dm)
                          case Left(reason) => complete(StatusCodes.Conflict, reason)
                        }
                  })
                )
              }
            },
            path(Segment / "invite") { rawFriend =>
              validUser(rawFriend) { friend =>
                post(entity(as[String]) { body =>
                  Try(read[MatchInvitePayload](body)).toOption match
                    case None          => complete(StatusCodes.BadRequest, "the body has to be a JSON object with a matchId field")
                    case Some(payload) => friendAction(accounts.inviteToMatch(user, friend, payload.matchId), "invite sent")
                })
              }
            }
          )
        }
      },
      path("events") {
        authenticatedQuery(tokens) { user =>
          extractWebSocketUpgrade { upgrade =>
            complete(upgrade.handleMessages(wsFlow(Sink.ignore, out => accounts.follow(user, out), out => accounts.unfollow(user, out))))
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
                      val snap = reply.update.flatMap(Protocol.decodeServerMessage(_).toOption).collect { case MatchUpdate(s) => s }
                      jsonOk(MatchStatusSnapshot(matchId, reply.node, snap.isDefined, snap))
                    }
                  }
                },
                post {
                  authenticated(tokens) { creator =>
                    parameters("players", "soldiers")((players, soldiers) => startMatch(matches, accounts, matchId, creator, players, soldiers))
                  }
                }
              )
            },
            path("play") {
              authenticatedQuery(tokens) { player =>
                extractWebSocketUpgrade { upgrade =>
                  complete(upgrade.handleMessages(playFlow(matches, matchId, player)))
                }
              }
            }
          )
        }
      }
    )

  private def jsonOk[A: Writer](value: A): Route =
    complete(HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/json`, write(value))))

  private def validUser(raw: String)(inner: String => Route): Route =
    val normalized = AccountRules.normalize(raw)
    if AccountRules.isValidUsername(normalized) then inner(normalized)
    else complete(StatusCodes.BadRequest, AccountRules.UsernameRule)

  private def authenticated(tokens: Tokens)(inner: String => Route): Route =
    optionalHeaderValueByName("Authorization") { header =>
      header.collect { case v if v.startsWith("Bearer ") => v.stripPrefix("Bearer ").trim }.flatMap(tokens.verify) match
        case Some(user) => inner(user)
        case None       => complete(StatusCodes.Unauthorized, "a valid token is needed")
    }

  private def authenticatedQuery(tokens: Tokens)(inner: String => Route): Route =
    parameter("token") { token =>
      tokens.verify(token) match
        case Some(user) => inner(user)
        case None       => complete(StatusCodes.Unauthorized, "the token is not valid or has expired")
    }

  private def credentialsOf(body: String): Either[String, AccountCredentials] =
    Try(read[AccountCredentials](body)).toEither.left.map(_ => "the body has to be a JSON object with a username and a password")

  private def register(accounts: AccountService, body: String)(using ExecutionContext): Route =
    credentialsOf(body) match
      case Left(msg) => complete(StatusCodes.BadRequest, msg)
      case Right(creds) =>
        val user = AccountRules.normalize(creds.username)
        if !AccountRules.isValidUsername(user) then complete(StatusCodes.BadRequest, AccountRules.UsernameRule)
        else if !AccountRules.isValidPassword(creds.password) then complete(StatusCodes.BadRequest, AccountRules.PasswordRule)
        else
          onSuccess(accounts.register(user, creds.password)) { created =>
            if created then complete(StatusCodes.Created, "account created")
            else complete(StatusCodes.Conflict, "that username is already taken")
          }

  private def login(accounts: AccountService, tokens: Tokens, body: String)(using ExecutionContext): Route =
    credentialsOf(body) match
      case Left(msg) => complete(StatusCodes.BadRequest, msg)
      case Right(creds) =>
        val user = AccountRules.normalize(creds.username)
        onSuccess(accounts.authenticate(user, creds.password)) { ok =>
          if ok then jsonOk(LoginReply(tokens.issue(user)))
          else complete(StatusCodes.Unauthorized, "wrong username or password")
        }

  private def friendAction(result: Future[Either[String, Unit]], okMsg: String)(using ExecutionContext): Route =
    onSuccess(result) {
      case Right(_)     => complete(StatusCodes.OK, okMsg)
      case Left(reason) => complete(StatusCodes.Conflict, reason)
    }

  private def startMatch(matches: MatchService, accounts: AccountService, matchId: String, creator: String, players: String, soldiers: String)(
      using ExecutionContext
  ): Route =
    val names = players.split(",").toSeq.map(AccountRules.normalize).filter(_.nonEmpty)
    soldiers.toIntOption match
      case None                               => complete(StatusCodes.BadRequest, "soldiers has to be a number")
      case Some(_) if !names.contains(creator) => complete(StatusCodes.Forbidden, "you can only start a match that you play")
      case Some(count) =>
        val started = Future.traverse(names)(n => accounts.exists(n).map(n -> _)).flatMap: checks =>
          checks.collectFirst { case (n, false) => n } match
            case Some(unknown) => Future.successful(MatchEntity.CommandResult.refused(s"there is no account called $unknown"))
            case None          => matches.start(matchId, names, count)
        onSuccess(started) { res =>
          res.refusal match
            case None         => complete(StatusCodes.OK, "started")
            case Some(reason) => complete(StatusCodes.Conflict, reason)
        }

  private def playFlow(matches: MatchService, matchId: String, player: String)(using system: ClassicActorSystemProvider): Flow[Message, Message, Any] =
    given ExecutionContext = system.classicSystem.dispatcher

    def textOf(msg: Message): Future[Option[String]] = msg match
      case t: TextMessage   => t.toStrict(TextTimeout).map(s => Some(s.text))
      case b: BinaryMessage => b.dataStream.runWith(Sink.ignore).map(_ => None)

    wsFlow(
      onConnect = outbox => {
        matches.follow(matchId, outbox)
        matches.snapshot(matchId).foreach: reply =>
          reply.update match
            case Some(json) => outbox ! json
            case None       => outbox ! Protocol.encode(ShotRejected("this match has not started yet"))
      },
      onDisconnect = outbox => matches.unfollow(matchId, outbox),
      incomingFor = outbox => {
        def reject(reason: String): Unit = outbox ! Protocol.encode(ShotRejected(reason))
        Flow[Message].mapAsync(1)(textOf).collect { case Some(text) => text }.to(Sink.foreach { text =>
          Protocol.decodeClientMessage(text) match
            case Left(error) => reject(error)
            case Right(SubmitShot(expr, dir)) =>
              matches.shoot(matchId, player, expr, dir).onComplete:
                case Success(res) => res.refusal.foreach(reject)
                case Failure(_)   => reject("the match does not answer")
            case Right(SendChat(chat)) =>
              val trimmed = chat.trim
              if trimmed.nonEmpty then matches.say(matchId, player, trimmed)
        })
      }
    )

  private def wsFlow(
      incoming: Sink[Message, Any],
      onConnect: ActorRef[String] => Unit,
      onDisconnect: ActorRef[String] => Unit
  )(using system: ClassicActorSystemProvider): Flow[Message, Message, Any] =
    wsFlow(onConnect, onDisconnect, _ => incoming)

  private def wsFlow(
      onConnect: ActorRef[String] => Unit,
      onDisconnect: ActorRef[String] => Unit,
      incomingFor: ActorRef[String] => Sink[Message, Any]
  )(using system: ClassicActorSystemProvider): Flow[Message, Message, Any] =
    given ExecutionContext = system.classicSystem.dispatcher
    val (outbox, outgoing) = ActorSource
      .actorRef[String](PartialFunction.empty, PartialFunction.empty, OutboxSize, OverflowStrategy.dropHead)
      .preMaterialize()
    onConnect(outbox)
    Flow
      .fromSinkAndSourceCoupled(incomingFor(outbox), outgoing.map(json => TextMessage(json): Message))
      .watchTermination() { (_, done) =>
        done.onComplete(_ => onDisconnect(outbox))
        NotUsed
      }
