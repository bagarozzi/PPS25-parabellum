package it.unibo.parabellum
package server

import controller.{GameState, MatchEngine, Team, TeamManager}
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Player, Soldier}
import model.function.Direction
import protocol.{AccountCredentials, ChatBroadcast, ClusterStatusSnapshot, DirectMessage, DirectMessageEvent, FriendsChanged, FriendsSnapshot, LoginReply, MatchInviteEvent, MatchInvitePayload, MatchStatusSnapshot, MatchUpdate, Protocol, SendChat, SendMessagePayload, ShotRejected, SubmitShot, UserEvent}
import snapshot.GameSnapshot
import util.Position
import com.typesafe.config.{Config, ConfigFactory}
import upickle.default.{read, write}
import org.apache.pekko.actor.typed.{ActorRef, Scheduler}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.scaladsl.model.{ContentTypes, StatusCodes}
import org.apache.pekko.http.scaladsl.model.headers.{Authorization, OAuth2BearerToken}
import org.apache.pekko.http.scaladsl.model.ws.{Message, TextMessage}
import org.apache.pekko.http.scaladsl.server.ValidationRejection
import org.apache.pekko.http.scaladsl.testkit.{ScalatestRouteTest, WSProbe}
import org.apache.pekko.persistence.testkit.scaladsl.EventSourcedBehaviorTestKit
import org.apache.pekko.util.Timeout
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.time.{Seconds, Span}
import scala.collection.concurrent.TrieMap
import scala.concurrent.Future
import scala.concurrent.duration.*

class GatewaySpec extends AnyFlatSpec with ScalatestRouteTest with Eventually:

  // a plain local actor system with in-memory journal/snapshot plugins: no cluster and no database file needed
  override def testConfig: Config =
    ConfigFactory
      .parseString("pekko.actor.provider = local")
      .withFallback(EventSourcedBehaviorTestKit.config)
      .withFallback(ConfigFactory.load())

  private val Password = "a good password"

  private def team(owner: String, x: Double, y: Double): Team =
    val soldier = Soldier.initSoldier(s"$owner-1", Position(x, y), owner, Direction.Positive)
    Team(Player.initPlayer(owner, normalImpactEffect()), Vector(soldier), 0)

  // the match is always the same: anna is on the left, luca on the right, and anna plays first
  private val duel: (Seq[String], Int) => MatchEngine =
    (_, _) => MatchEngine(GameState(TeamManager(Vector(team("anna", -5, 0), team("luca", 5, 0)), 0), Set.empty, Set.empty, None, None))

  /** The matches of a single node, with no cluster: every match is a local actor and the followers are kept in a map. */
  private class LocalMatches extends MatchService:
    private given Scheduler = system.toTyped.scheduler
    private given Timeout = Timeout(5.seconds)

    private val entities = TrieMap.empty[String, ActorRef[MatchEntity.Command]]
    val followers = TrieMap.empty[String, Set[ActorRef[String]]]

    private def publish(matchId: String, json: String): Unit =
      followers.getOrElse(matchId, Set.empty).foreach(_ ! json)

    private def entity(matchId: String): ActorRef[MatchEntity.Command] = synchronized {
      entities.getOrElseUpdate(
        matchId,
        system.spawn(MatchEntity.withPublisher(matchId, "test-node", json => publish(matchId, json), duel), s"match-$matchId")
      )
    }

    override def start(matchId: String, players: Seq[String], soldiers: Int): Future[MatchEntity.CommandResult] =
      entity(matchId).ask[MatchEntity.CommandResult](MatchEntity.Start(players, soldiers, _))

    override def shoot(matchId: String, player: String, expression: String, direction: Direction): Future[MatchEntity.CommandResult] =
      entity(matchId).ask[MatchEntity.CommandResult](MatchEntity.Shoot(player, expression, direction, _))

    override def snapshot(matchId: String): Future[MatchEntity.SnapshotReply] =
      entity(matchId).ask[MatchEntity.SnapshotReply](MatchEntity.GetSnapshot(_))

    override def say(matchId: String, player: String, text: String): Unit =
      entity(matchId) ! MatchEntity.Say(player, text)

    override def follow(matchId: String, subscriber: ActorRef[String]): Unit =
      followers.updateWith(matchId)(current => Some(current.getOrElse(Set.empty) + subscriber))

    override def unfollow(matchId: String, subscriber: ActorRef[String]): Unit =
      followers.updateWith(matchId)(current => Some(current.getOrElse(Set.empty) - subscriber))

  /** The accounts of a single node, with no cluster and no database: the passwords are kept as they are. */
  private class LocalAccounts extends AccountService:
    private val passwords = TrieMap.empty[String, String]
    private val friendsMap = TrieMap.empty[String, Set[String]]
    private val incomingMap = TrieMap.empty[String, Set[String]]
    private val outgoingMap = TrieMap.empty[String, Set[String]]
    private val messagesMap = TrieMap.empty[(String, String), Vector[DirectMessage]]
    private val eventSubscribers = TrieMap.empty[String, Set[ActorRef[String]]]

    private def notifyUser(username: String, event: UserEvent): Unit =
      val json = write[UserEvent](event)
      eventSubscribers.getOrElse(username, Set.empty).foreach(_ ! json)

    override def register(username: String, password: String): Future[Boolean] =
      Future.successful(passwords.putIfAbsent(username, password).isEmpty)

    override def authenticate(username: String, password: String): Future[Boolean] =
      Future.successful(passwords.get(username).contains(password))

    override def exists(username: String): Future[Boolean] =
      Future.successful(passwords.contains(username))

    override def friends(username: String): Future[FriendsSnapshot] = synchronized {
      Future.successful(
        FriendsSnapshot(
          friendsMap.getOrElse(username, Set.empty).toSeq.sorted,
          incomingMap.getOrElse(username, Set.empty).toSeq.sorted,
          outgoingMap.getOrElse(username, Set.empty).toSeq.sorted
        )
      )
    }

    override def sendFriendRequest(from: String, to: String): Future[Either[String, Unit]] = synchronized {
      if from == to then Future.successful(Left("you cannot add yourself as a friend"))
      else if !passwords.contains(to) then Future.successful(Left(s"there is no account called $to"))
      else if friendsMap.getOrElse(from, Set.empty).contains(to) then Future.successful(Left(s"you are already friends with $to"))
      else if outgoingMap.getOrElse(from, Set.empty).contains(to) then Future.successful(Left(s"friend request to $to already sent"))
      else
        outgoingMap.updateWith(from)(s => Some(s.getOrElse(Set.empty) + to))
        incomingMap.updateWith(to)(s => Some(s.getOrElse(Set.empty) + from))
        notifyUser(to, FriendsChanged())
        Future.successful(Right(()))
    }

    override def acceptFriendRequest(username: String, from: String): Future[Either[String, Unit]] = synchronized {
      if !incomingMap.getOrElse(username, Set.empty).contains(from) then
        Future.successful(Left(s"there is no friend request from $from"))
      else
        incomingMap.updateWith(username)(s => Some(s.getOrElse(Set.empty) - from))
        outgoingMap.updateWith(from)(s => Some(s.getOrElse(Set.empty) - username))
        friendsMap.updateWith(username)(s => Some(s.getOrElse(Set.empty) + from))
        friendsMap.updateWith(from)(s => Some(s.getOrElse(Set.empty) + username))
        notifyUser(from, FriendsChanged())
        Future.successful(Right(()))
    }

    override def declineFriendRequest(username: String, from: String): Future[Either[String, Unit]] = synchronized {
      if !incomingMap.getOrElse(username, Set.empty).contains(from) then
        Future.successful(Left(s"there is no friend request from $from"))
      else
        incomingMap.updateWith(username)(s => Some(s.getOrElse(Set.empty) - from))
        outgoingMap.updateWith(from)(s => Some(s.getOrElse(Set.empty) - username))
        notifyUser(from, FriendsChanged())
        Future.successful(Right(()))
    }

    override def chatHistory(username: String, other: String): Future[Seq[DirectMessage]] = synchronized {
      Future.successful(messagesMap.getOrElse((username, other), Vector.empty))
    }

    override def sendDirectMessage(from: String, to: String, text: String): Future[Either[String, DirectMessage]] = synchronized {
      val trimmed = text.trim
      if !friendsMap.getOrElse(from, Set.empty).contains(to) then Future.successful(Left(s"you are not friends with $to"))
      else if trimmed.isEmpty then Future.successful(Left("message cannot be empty"))
      else
        val dm = DirectMessage(from, to, trimmed, System.currentTimeMillis())
        messagesMap.updateWith((from, to))(v => Some(v.getOrElse(Vector.empty) :+ dm))
        messagesMap.updateWith((to, from))(v => Some(v.getOrElse(Vector.empty) :+ dm))
        notifyUser(to, DirectMessageEvent(dm))
        Future.successful(Right(dm))
    }

    override def follow(username: String, subscriber: ActorRef[String]): Unit =
      eventSubscribers.updateWith(username)(s => Some(s.getOrElse(Set.empty) + subscriber))

    override def unfollow(username: String, subscriber: ActorRef[String]): Unit =
      eventSubscribers.updateWith(username)(s => Some(s.getOrElse(Set.empty) - subscriber))

    override def inviteToMatch(from: String, to: String, matchId: String): Future[Either[String, Unit]] = synchronized {
      if !friendsMap.getOrElse(to, Set.empty).contains(from) then Future.successful(Left(s"you are not friends with $to"))
      else
        notifyUser(to, MatchInviteEvent(from, matchId))
        Future.successful(Right(()))
    }

  private val matches = new LocalMatches
  private val accounts = new LocalAccounts
  private val tokens = new Tokens("a-secret-that-is-only-used-by-the-tests-0123456789", 1.hour)
  private val routes = Gateway.routes(matches, accounts, tokens)(using system)

  private def jsonPost(path: String, body: String) = Post(path).withEntity(ContentTypes.`application/json`, body)

  private def credentials(username: String, password: String = Password): String = write(AccountCredentials(username, password))

  private def withToken(token: String) = addHeader(Authorization(OAuth2BearerToken(token)))

  private def registerAccount(username: String): Unit =
    jsonPost("/register", credentials(username)) ~> routes ~> check {
      assert(status == StatusCodes.Created)
    }

  private def loginToken(username: String): String =
    jsonPost("/login", credentials(username)) ~> routes ~> check {
      assert(status == StatusCodes.OK)
      read[LoginReply](responseAs[String]).token
    }

  // both accounts exist before any match is started: a match can only be played by existing accounts
  private lazy val registered: Unit = { registerAccount("anna"); registerAccount("luca") }
  private lazy val annaToken: String = { registered; loginToken("anna") }
  private lazy val lucaToken: String = { registered; loginToken("luca") }

  private def startMatch(matchId: String): Unit =
    Post(s"/matches/$matchId?players=anna,luca&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
    }

  private def followersOf(matchId: String): Int = matches.followers.getOrElse(matchId, Set.empty).size

  private def textOf(message: Message): String = message match
    case TextMessage.Strict(text) => text
    case other => fail(s"a text message was expected, got $other")

  private def update(message: Message): GameSnapshot =
    Protocol.decodeServerMessage(textOf(message)) match
      case Right(MatchUpdate(snapshot)) => snapshot
      case other => fail(s"a MatchUpdate was expected, got $other")

  private def refusalReason(message: Message): String =
    Protocol.decodeServerMessage(textOf(message)) match
      case Right(ShotRejected(reason)) => reason
      case other => fail(s"a ShotRejected was expected, got $other")

  "The gateway" should "say that it is alive" in {
    Get("/health") ~> routes ~> check {
      assert(responseAs[String] == "ok")
    }
  }

  it should "register an account, and refuse to register the same username twice" in {
    jsonPost("/register", credentials("sara")) ~> routes ~> check {
      assert(status == StatusCodes.Created)
    }
    jsonPost("/register", credentials("sara")) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
    }
  }

  it should "not tell apart the usernames that only differ in upper and lower case" in {
    jsonPost("/register", credentials("Marco")) ~> routes ~> check {
      assert(status == StatusCodes.Created)
    }
    jsonPost("/register", credentials("MARCO")) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
    }
  }

  it should "say what is wrong with a registration" in {
    jsonPost("/register", credentials("no")) ~> routes ~> check {
      assert(status == StatusCodes.BadRequest)
    }
    jsonPost("/register", credentials("valid_name", "short")) ~> routes ~> check {
      assert(status == StatusCodes.BadRequest)
    }
    jsonPost("/register", "this is not json") ~> routes ~> check {
      assert(status == StatusCodes.BadRequest)
    }
  }

  it should "give a token to who logs in, and the token says who he is" in {
    registerAccount("elena")
    val token = loginToken("elena")
    assert(tokens.verify(token) == Some("elena"))
  }

  it should "not care about upper and lower case in the username of a login" in {
    registerAccount("paolo")
    jsonPost("/login", credentials("PAOLO")) ~> routes ~> check {
      assert(status == StatusCodes.OK)
      assert(tokens.verify(read[LoginReply](responseAs[String]).token) == Some("paolo"))
    }
  }

  it should "refuse a login with the wrong password or an unknown username, without telling which one" in {
    registerAccount("giulia")
    jsonPost("/login", credentials("giulia", "the wrong password")) ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
      assert(responseAs[String] == "wrong username or password")
    }
    jsonPost("/login", credentials("nobody-is-called-like-this")) ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
      assert(responseAs[String] == "wrong username or password")
    }
  }

  it should "start a match only for who has a token" in {
    Post("/matches/auth-1?players=anna,luca&soldiers=1") ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
    }
    Post("/matches/auth-1?players=anna,luca&soldiers=1") ~> withToken("not.a.token") ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
    }
  }

  it should "start a match, and refuse to start it twice" in {
    Post("/matches/http-1?players=anna,luca&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
    }
    Post("/matches/http-1?players=anna,luca&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
      assert(responseAs[String].contains("already started"))
    }
  }

  it should "refuse a match with a player who has no account" in {
    Post("/matches/http-2?players=anna,ghost&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
      assert(responseAs[String].contains("ghost"))
    }
  }

  it should "let a user start only the matches that he plays" in {
    Post("/matches/http-4?players=luca,ghost&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.Forbidden)
    }
  }

  it should "say why a match cannot be started" in {
    Post("/matches/http-3?players=anna&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
    }
    Post("/matches/http-3?players=anna,luca&soldiers=many") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.BadRequest)
    }
  }

  it should "not accept an id that is not a simple word" in {
    Post("/matches/bad%20id?players=anna,luca&soldiers=1") ~> withToken(annaToken) ~> routes ~> check {
      assert(rejections.exists(_.isInstanceOf[ValidationRejection]))
    }
  }

  it should "not let anybody follow a match without a valid token" in {
    startMatch("ws-0")
    val noToken = WSProbe()
    WS("/matches/ws-0/play", noToken.flow) ~> routes ~> check {
      assert(rejections.nonEmpty)
    }
    val badToken = WSProbe()
    WS("/matches/ws-0/play?token=not.a.token", badToken.flow) ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
    }
    assert(followersOf("ws-0") == 0)
  }

  it should "not follow a match when the request is not a WebSocket one" in {
    startMatch("ws-00")
    Get(s"/matches/ws-00/play?token=$annaToken") ~> routes ~> check {
      assert(rejections.nonEmpty)
    }
    assert(followersOf("ws-00") == 0)
  }

  it should "give who connects the current state of the match, even if nothing is happening" in {
    startMatch("ws-1")
    val client = WSProbe()
    WS(s"/matches/ws-1/play?token=$annaToken", client.flow) ~> routes ~> check {
      assert(isWebSocketUpgrade)
      val first = update(client.expectMessage())
      assert(first.players == Vector("anna", "luca"))
      assert(first.turn.owner == "anna")
      client.sendCompletion()
      client.expectCompletion()
    }
  }

  it should "tell who connects to a match that has not started that it has not" in {
    val client = WSProbe()
    WS(s"/matches/ws-never-started/play?token=$annaToken", client.flow) ~> routes ~> check {
      assert(refusalReason(client.expectMessage()).contains("not started"))
      client.sendCompletion()
    }
  }

  it should "tell a player who shoots out of turn that the shot is refused" in {
    startMatch("ws-2")
    val client = WSProbe()
    WS(s"/matches/ws-2/play?token=$lucaToken", client.flow) ~> routes ~> check {
      client.expectMessage() // the current state of the match
      client.sendMessage(Protocol.encode(SubmitShot("0", Direction.Positive)))
      assert(refusalReason(client.expectMessage()).contains("not your turn"))
      client.sendCompletion()
    }
  }

  it should "tell a player why a shot is refused, and let him try again" in {
    startMatch("ws-3")
    val client = WSProbe()
    WS(s"/matches/ws-3/play?token=$annaToken", client.flow) ~> routes ~> check {
      client.expectMessage() // the current state of the match
      client.sendMessage(Protocol.encode(SubmitShot("2 * (x", Direction.Positive)))
      assert(refusalReason(client.expectMessage()).nonEmpty)

      client.sendMessage(Protocol.encode(SubmitShot("0", Direction.Positive)))
      val flying = Iterator.continually(update(client.expectMessage())).find(_.projectile.isDefined)
      assert(flying.isDefined)
      client.sendCompletion()
    }
  }

  it should "answer a message that is not a message of the protocol" in {
    startMatch("ws-4")
    val client = WSProbe()
    WS(s"/matches/ws-4/play?token=$annaToken", client.flow) ~> routes ~> check {
      client.expectMessage() // the current state of the match
      client.sendMessage("this is not json")
      assert(refusalReason(client.expectMessage()).contains("Invalid message"))
      client.sendCompletion()
    }
  }

  it should "send the updates of the match to every client that follows it" in {
    startMatch("ws-5")
    val shooter = WSProbe()
    val spectator = WSProbe()
    WS(s"/matches/ws-5/play?token=$lucaToken", spectator.flow) ~> routes ~> check {
      spectator.expectMessage() // the current state of the match
      eventually(timeout(Span(5, Seconds)))(assert(followersOf("ws-5") == 1))

      WS(s"/matches/ws-5/play?token=$annaToken", shooter.flow) ~> routes ~> check {
        shooter.expectMessage() // the current state of the match
        shooter.sendMessage(Protocol.encode(SubmitShot("0", Direction.Positive)))

        val seenByShooter = Iterator.continually(update(shooter.expectMessage())).find(_.projectile.isDefined)
        val seenBySpectator = Iterator.continually(update(spectator.expectMessage())).find(_.projectile.isDefined)
        assert(seenByShooter.isDefined && seenBySpectator.isDefined)
        shooter.sendCompletion()
      }
      spectator.sendCompletion()
    }
  }

  it should "stop following the match when the client leaves" in {
    startMatch("ws-6")
    val client = WSProbe()
    WS(s"/matches/ws-6/play?token=$annaToken", client.flow) ~> routes ~> check {
      client.expectMessage() // the current state of the match
      eventually(timeout(Span(5, Seconds)))(assert(followersOf("ws-6") == 1))
      client.sendCompletion()
      client.expectCompletion()
    }
    eventually(timeout(Span(5, Seconds)))(assert(followersOf("ws-6") == 0))
  }

  it should "manage friends and friend requests only for authenticated users" in {
    Get("/friends") ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
    }

    // anna sends a friend request to luca
    Post("/friends/requests/luca") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
    }

    // anna sees luca in outgoing, luca sees anna in incoming
    Get("/friends") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
      assert(read[FriendsSnapshot](responseAs[String]) == FriendsSnapshot(Seq.empty, Seq.empty, Seq("luca")))
    }
    Get("/friends") ~> withToken(lucaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
      assert(read[FriendsSnapshot](responseAs[String]) == FriendsSnapshot(Seq.empty, Seq("anna"), Seq.empty))
    }

    // luca accepts anna's request -> both become friends
    Post("/friends/requests/anna/accept") ~> withToken(lucaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
    }
    Get("/friends") ~> withToken(annaToken) ~> routes ~> check {
      assert(read[FriendsSnapshot](responseAs[String]) == FriendsSnapshot(Seq("luca"), Seq.empty, Seq.empty))
    }
    Get("/friends") ~> withToken(lucaToken) ~> routes ~> check {
      assert(read[FriendsSnapshot](responseAs[String]) == FriendsSnapshot(Seq("anna"), Seq.empty, Seq.empty))
    }

    // invalid target or nonexistent account is refused
    Post("/friends/requests/no-such-user") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
    }
    Post("/friends/requests/a") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.BadRequest)
    }

    // declining a request removes it from both sides
    registerAccount("chiara")
    val chiaraToken = loginToken("chiara")
    Post("/friends/requests/chiara") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
    }
    Post("/friends/requests/anna/decline") ~> withToken(chiaraToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
    }
    Get("/friends") ~> withToken(annaToken) ~> routes ~> check {
      assert(read[FriendsSnapshot](responseAs[String]).outgoing.isEmpty)
    }
    Get("/friends") ~> withToken(chiaraToken) ~> routes ~> check {
      assert(read[FriendsSnapshot](responseAs[String]).incoming.isEmpty)
    }
  }

  it should "broadcast in-game chat messages to all followers of a match" in {
    startMatch("ws-chat")
    val annaClient = WSProbe()
    val lucaClient = WSProbe()
    WS(s"/matches/ws-chat/play?token=$annaToken", annaClient.flow) ~> routes ~> check {
      annaClient.expectMessage() // initial snapshot
      WS(s"/matches/ws-chat/play?token=$lucaToken", lucaClient.flow) ~> routes ~> check {
        lucaClient.expectMessage() // initial snapshot
        annaClient.sendMessage(Protocol.encode(SendChat("good luck!")))
        assert(Protocol.decodeServerMessage(textOf(annaClient.expectMessage())) == Right(ChatBroadcast("anna", "good luck!")))
        assert(Protocol.decodeServerMessage(textOf(lucaClient.expectMessage())) == Right(ChatBroadcast("anna", "good luck!")))
        lucaClient.sendCompletion()
      }
      annaClient.sendCompletion()
    }
  }

  it should "exchange direct messages between friends and push real-time events" in {
    // anna and luca are already friends from the previous test; chiara is not
    jsonPost("/friends/chiara/messages", write(SendMessagePayload("hi"))) ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.Conflict)
    }

    val lucaEvents = WSProbe()
    WS(s"/events?token=$lucaToken", lucaEvents.flow) ~> routes ~> check {
      jsonPost("/friends/luca/messages", write(SendMessagePayload("ciao luca!"))) ~> withToken(annaToken) ~> routes ~> check {
        assert(status == StatusCodes.OK)
        val sent = read[DirectMessage](responseAs[String])
        assert(sent.from == "anna" && sent.to == "luca" && sent.text == "ciao luca!")
      }

      val pushed = read[UserEvent](textOf(lucaEvents.expectMessage()))
      pushed match
        case DirectMessageEvent(dm) => assert(dm.from == "anna" && dm.text == "ciao luca!")
        case other => fail(s"expected DirectMessageEvent, got $other")

      Get("/friends/anna/messages") ~> withToken(lucaToken) ~> routes ~> check {
        assert(status == StatusCodes.OK)
        val history = read[Seq[DirectMessage]](responseAs[String])
        assert(history.exists(m => m.from == "anna" && m.text == "ciao luca!"))
      }

      jsonPost("/friends/luca/invite", write(MatchInvitePayload("duel-99"))) ~> withToken(annaToken) ~> routes ~> check {
        assert(status == StatusCodes.OK)
      }
      assert(read[UserEvent](textOf(lucaEvents.expectMessage())) == MatchInviteEvent("anna", "duel-99"))

      lucaEvents.sendCompletion()
    }
  }

  it should "expose cluster membership status and return 503 on /health when a node is not Up" in {
    Get("/cluster/status") ~> routes ~> check {
      assert(status == StatusCodes.OK)
      val snap = read[ClusterStatusSnapshot](responseAs[String])
      assert(snap.selfStatus == "Up" && snap.upMembers == Seq("local"))
    }

    val downedInspector = new ClusterInspector:
      override def isHealthy: Boolean = false
      override def status(): ClusterStatusSnapshot =
        ClusterStatusSnapshot("pekko://ParabellumCluster@node3:2553", "Down", None, Seq.empty, Seq("pekko://ParabellumCluster@node1:2551"))

    val downedRoutes = Gateway.routes(matches, accounts, tokens, downedInspector)(using system)
    Get("/health") ~> downedRoutes ~> check {
      assert(status == StatusCodes.ServiceUnavailable)
    }
  }

  it should "report the hosting node and board state of a sharded match on GET /matches/{id}" in {
    Get("/matches/inspect-1") ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized)
    }

    Get("/matches/inspect-1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
      val before = read[MatchStatusSnapshot](responseAs[String])
      assert(before.matchId == "inspect-1" && before.hostNode == "test-node" && !before.started && before.snapshot.isEmpty)
    }

    startMatch("inspect-1")

    Get("/matches/inspect-1") ~> withToken(annaToken) ~> routes ~> check {
      assert(status == StatusCodes.OK)
      val after = read[MatchStatusSnapshot](responseAs[String])
      assert(after.started && after.hostNode == "test-node" && after.snapshot.exists(_.turn.owner == "anna"))
    }
  }

  "ServerMain.withSeedNodesFromEnv" should "override seed-nodes when CLUSTER_SEEDS is set" in {
    val base = com.typesafe.config.ConfigFactory.load()
    val updated = ServerMain.withSeedNodesFromEnv(
      base,
      Some("pekko://ParabellumCluster@node1:2551, pekko://ParabellumCluster@node2:2552")
    )
    import scala.jdk.CollectionConverters.*
    assert(
      updated.getStringList("pekko.cluster.seed-nodes").asScala.toSeq ==
        Seq("pekko://ParabellumCluster@node1:2551", "pekko://ParabellumCluster@node2:2552")
    )
  }
