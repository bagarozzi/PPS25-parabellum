package it.unibo.parabellum
package server

import controller.{GameState, MatchEngine, Team, TeamManager}
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Player, Soldier}
import model.function.Direction
import protocol.*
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
import scala.jdk.CollectionConverters.*

class GatewaySpec extends AnyFlatSpec with ScalatestRouteTest with Eventually:

  override def testConfig: Config =
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(EventSourcedBehaviorTestKit.config).withFallback(ConfigFactory.load())

  private val Password = "a good password"

  private def team(owner: String, x: Double): Team =
    Team(Player.initPlayer(owner, normalImpactEffect()), Vector(Soldier.initSoldier(s"$owner-1", Position(x, 0), owner, Direction.Positive)), 0)

  private val duel: (Seq[String], Int) => MatchEngine =
    (_, _) => MatchEngine(GameState(TeamManager(Vector(team("anna", -5), team("luca", 5)), 0), Set.empty, Set.empty, None, None))

  private class LocalMatches extends MatchService:
    private given Scheduler = system.toTyped.scheduler
    private given Timeout = Timeout(5.seconds)
    private val entities = TrieMap.empty[String, ActorRef[MatchEntity.Command]]
    val followers = TrieMap.empty[String, Set[ActorRef[String]]]

    private def entity(id: String) = synchronized {
      entities.getOrElseUpdate(id, system.spawn(MatchEntity.withPublisher(id, "test-node", j => followers.getOrElse(id, Set.empty).foreach(_ ! j), duel), s"match-$id"))
    }
    override def start(id: String, players: Seq[String], soldiers: Int) = entity(id).ask(MatchEntity.Start(players, soldiers, _))
    override def shoot(id: String, player: String, expr: String, dir: Direction) = entity(id).ask(MatchEntity.Shoot(player, expr, dir, _))
    override def snapshot(id: String) = entity(id).ask(MatchEntity.GetSnapshot(_))
    override def say(id: String, player: String, text: String): Unit = entity(id) ! MatchEntity.Say(player, text)
    override def follow(id: String, sub: ActorRef[String]): Unit = followers.updateWith(id)(s => Some(s.getOrElse(Set.empty) + sub))
    override def unfollow(id: String, sub: ActorRef[String]): Unit = followers.updateWith(id)(s => Some(s.getOrElse(Set.empty) - sub))

  private class LocalAccounts extends AccountService:
    private val passwords = TrieMap.empty[String, String]
    private val friendsMap = TrieMap.empty[String, Set[String]]
    private val incomingMap = TrieMap.empty[String, Set[String]]
    private val outgoingMap = TrieMap.empty[String, Set[String]]
    private val messagesMap = TrieMap.empty[(String, String), Vector[DirectMessage]]
    private val subs = TrieMap.empty[String, Set[ActorRef[String]]]

    private def push(u: String, ev: UserEvent): Unit = subs.getOrElse(u, Set.empty).foreach(_ ! write[UserEvent](ev))
    private def mod[V](m: TrieMap[String, Set[V]], k: String, f: Set[V] => Set[V]): Unit =
      m.updateWith(k)(s => Some(f(s.getOrElse(Set.empty))))

    override def register(u: String, p: String) = Future.successful(passwords.putIfAbsent(u, p).isEmpty)
    override def authenticate(u: String, p: String) = Future.successful(passwords.get(u).contains(p))
    override def exists(u: String) = Future.successful(passwords.contains(u))
    override def friends(u: String) = synchronized {
      Future.successful(FriendsSnapshot(friendsMap.getOrElse(u, Set.empty).toSeq.sorted, incomingMap.getOrElse(u, Set.empty).toSeq.sorted, outgoingMap.getOrElse(u, Set.empty).toSeq.sorted))
    }
    override def sendFriendRequest(from: String, to: String) = synchronized {
      if from == to then Future.successful(Left("cannot add self"))
      else if !passwords.contains(to) then Future.successful(Left(s"no account $to"))
      else if friendsMap.getOrElse(from, Set.empty).contains(to) then Future.successful(Left("already friends"))
      else { mod(outgoingMap, from, _ + to); mod(incomingMap, to, _ + from); push(to, FriendsChanged()); Future.successful(Right(())) }
    }
    override def acceptFriendRequest(u: String, from: String) = synchronized {
      if !incomingMap.getOrElse(u, Set.empty).contains(from) then Future.successful(Left("no request"))
      else { mod(incomingMap, u, _ - from); mod(outgoingMap, from, _ - u); mod(friendsMap, u, _ + from); mod(friendsMap, from, _ + u); push(from, FriendsChanged()); Future.successful(Right(())) }
    }
    override def declineFriendRequest(u: String, from: String) = synchronized {
      if !incomingMap.getOrElse(u, Set.empty).contains(from) then Future.successful(Left("no request"))
      else { mod(incomingMap, u, _ - from); mod(outgoingMap, from, _ - u); push(from, FriendsChanged()); Future.successful(Right(())) }
    }
    override def chatHistory(u: String, other: String) = synchronized(Future.successful(messagesMap.getOrElse((u, other), Vector.empty)))
    override def sendDirectMessage(from: String, to: String, text: String) = synchronized {
      if !friendsMap.getOrElse(from, Set.empty).contains(to) then Future.successful(Left("not friends"))
      else if text.trim.isEmpty then Future.successful(Left("empty"))
      else
        val dm = DirectMessage(from, to, text.trim, System.currentTimeMillis())
        messagesMap.updateWith((from, to))(v => Some(v.getOrElse(Vector.empty) :+ dm))
        messagesMap.updateWith((to, from))(v => Some(v.getOrElse(Vector.empty) :+ dm))
        push(to, DirectMessageEvent(dm))
        Future.successful(Right(dm))
    }
    override def inviteToMatch(from: String, to: String, matchId: String) = synchronized {
      if !friendsMap.getOrElse(to, Set.empty).contains(from) then Future.successful(Left("not friends"))
      else { push(to, MatchInviteEvent(from, matchId)); Future.successful(Right(())) }
    }
    override def follow(u: String, sub: ActorRef[String]): Unit = mod(subs, u, _ + sub)
    override def unfollow(u: String, sub: ActorRef[String]): Unit = mod(subs, u, _ - sub)

  private val matches = new LocalMatches
  private val accounts = new LocalAccounts
  private val tokens = new Tokens("a-secret-that-is-only-used-by-the-tests-0123456789", 1.hour)
  private val routes = Gateway.routes(matches, accounts, tokens)(using system)

  private def jsonPost(path: String, body: String) = Post(path).withEntity(ContentTypes.`application/json`, body)
  private def creds(user: String, pw: String = Password) = write(AccountCredentials(user, pw))
  private def auth(token: String) = addHeader(Authorization(OAuth2BearerToken(token)))
  private def registerUser(u: String): Unit = jsonPost("/register", creds(u)) ~> routes ~> check(assert(status == StatusCodes.Created))
  private def loginToken(u: String): String = jsonPost("/login", creds(u)) ~> routes ~> check { assert(status == StatusCodes.OK); read[LoginReply](responseAs[String]).token }

  private lazy val annaToken: String = { registerUser("anna"); registerUser("luca"); loginToken("anna") }
  private lazy val lucaToken: String = { annaToken; loginToken("luca") }

  private def startMatch(id: String): Unit =
    Post(s"/matches/$id?players=anna,luca&soldiers=1") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.OK))

  private def textOf(msg: Message): String = msg match
    case TextMessage.Strict(t) => t
    case other                 => fail(s"expected TextMessage, got $other")

  private def update(msg: Message): GameSnapshot = Protocol.decodeServerMessage(textOf(msg)) match
    case Right(MatchUpdate(snap)) => snap
    case other                    => fail(s"expected MatchUpdate, got $other")

  private def refusal(msg: Message): String = Protocol.decodeServerMessage(textOf(msg)) match
    case Right(ShotRejected(r)) => r
    case other                  => fail(s"expected ShotRejected, got $other")

  "The gateway" should "expose /health, /cluster/status, and 503 when downed" in {
    Get("/health") ~> routes ~> check(assert(responseAs[String] == "ok"))
    Get("/cluster/status") ~> routes ~> check {
      assert(status == StatusCodes.OK && read[ClusterStatusSnapshot](responseAs[String]).selfStatus == "Up")
    }
    val downed = new ClusterInspector:
      override def isHealthy: Boolean = false
      override def status(): ClusterStatusSnapshot = ClusterStatusSnapshot("n3", "Down", None, Seq.empty, Seq("n1"))
    Get("/health") ~> Gateway.routes(matches, accounts, tokens, downed)(using system) ~> check(assert(status == StatusCodes.ServiceUnavailable))
  }

  it should "register and authenticate accounts with case-insensitive usernames and validation" in {
    jsonPost("/register", creds("Marco")) ~> routes ~> check(assert(status == StatusCodes.Created))
    jsonPost("/register", creds("MARCO")) ~> routes ~> check(assert(status == StatusCodes.Conflict))
    jsonPost("/register", creds("no")) ~> routes ~> check(assert(status == StatusCodes.BadRequest))
    jsonPost("/register", creds("valid_name", "short")) ~> routes ~> check(assert(status == StatusCodes.BadRequest))
    jsonPost("/register", "not json") ~> routes ~> check(assert(status == StatusCodes.BadRequest))

    jsonPost("/login", creds("MARCO")) ~> routes ~> check {
      assert(status == StatusCodes.OK && tokens.verify(read[LoginReply](responseAs[String]).token) == Some("marco"))
    }
    jsonPost("/login", creds("marco", "wrong-password")) ~> routes ~> check {
      assert(status == StatusCodes.Unauthorized && responseAs[String] == "wrong username or password")
    }
    jsonPost("/login", creds("ghost")) ~> routes ~> check(assert(status == StatusCodes.Unauthorized))
  }

  it should "enforce auth, player existence, and validation when starting or inspecting matches" in {
    Post("/matches/m1?players=anna,luca&soldiers=1") ~> routes ~> check(assert(status == StatusCodes.Unauthorized))
    Post("/matches/m1?players=anna,luca&soldiers=1") ~> auth("bad") ~> routes ~> check(assert(status == StatusCodes.Unauthorized))
    Post("/matches/bad%20id?players=anna,luca&soldiers=1") ~> auth(annaToken) ~> routes ~> check(assert(rejections.exists(_.isInstanceOf[ValidationRejection])))
    Post("/matches/m1?players=luca,ghost&soldiers=1") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.Forbidden))
    Post("/matches/m1?players=anna,ghost&soldiers=1") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.Conflict))
    Post("/matches/m1?players=anna,luca&soldiers=many") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.BadRequest))

    Get("/matches/m1") ~> auth(annaToken) ~> routes ~> check {
      val s = read[MatchStatusSnapshot](responseAs[String])
      assert(!s.started && s.hostNode == "test-node" && s.snapshot.isEmpty)
    }
    startMatch("m1")
    Post("/matches/m1?players=anna,luca&soldiers=1") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.Conflict))
    Get("/matches/m1") ~> auth(annaToken) ~> routes ~> check {
      val s = read[MatchStatusSnapshot](responseAs[String])
      assert(s.started && s.snapshot.exists(_.turn.owner == "anna"))
    }
  }

  it should "stream match snapshots, enforce turns/syntax, broadcast in-game chat, and clean up followers over WebSocket" in {
    startMatch("ws-1")
    WS("/matches/ws-1/play?token=bad", WSProbe().flow) ~> routes ~> check(assert(status == StatusCodes.Unauthorized))

    val unstarted = WSProbe()
    WS(s"/matches/never-started/play?token=$annaToken", unstarted.flow) ~> routes ~> check {
      assert(refusal(unstarted.expectMessage()).contains("not started"))
      unstarted.sendCompletion()
    }

    val anna = WSProbe()
    val luca = WSProbe()
    WS(s"/matches/ws-1/play?token=$lucaToken", luca.flow) ~> routes ~> check {
      assert(update(luca.expectMessage()).turn.owner == "anna")
      luca.sendMessage(Protocol.encode(SubmitShot("0", Direction.Positive)))
      assert(refusal(luca.expectMessage()).contains("not your turn"))

      WS(s"/matches/ws-1/play?token=$annaToken", anna.flow) ~> routes ~> check {
        assert(update(anna.expectMessage()).players == Vector("anna", "luca"))
        anna.sendMessage("not json")
        assert(refusal(anna.expectMessage()).contains("Invalid message"))
        anna.sendMessage(Protocol.encode(SubmitShot("2 * (x", Direction.Positive)))
        assert(refusal(anna.expectMessage()).nonEmpty)

        anna.sendMessage(Protocol.encode(SendChat("good luck!")))
        assert(Protocol.decodeServerMessage(textOf(anna.expectMessage())) == Right(ChatBroadcast("anna", "good luck!")))
        assert(Protocol.decodeServerMessage(textOf(luca.expectMessage())) == Right(ChatBroadcast("anna", "good luck!")))

        anna.sendMessage(Protocol.encode(SubmitShot("0", Direction.Positive)))
        assert(Iterator.continually(update(anna.expectMessage())).exists(_.projectile.isDefined))
        assert(Iterator.continually(update(luca.expectMessage())).exists(_.projectile.isDefined))
        anna.sendCompletion()
      }
      luca.sendCompletion()
    }
    eventually(timeout(Span(5, Seconds)))(assert(matches.followers.getOrElse("ws-1", Set.empty).isEmpty))
  }

  it should "handle friend requests, direct messages, match invitations, and real-time /events pushes" in {
    Get("/friends") ~> routes ~> check(assert(status == StatusCodes.Unauthorized))
    Post("/friends/requests/luca") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.OK))
    Post("/friends/requests/anna/accept") ~> auth(lucaToken) ~> routes ~> check(assert(status == StatusCodes.OK))
    Get("/friends") ~> auth(annaToken) ~> routes ~> check(assert(read[FriendsSnapshot](responseAs[String]).friends == Seq("luca")))

    registerUser("chiara")
    val chiaraToken = loginToken("chiara")
    Post("/friends/requests/chiara") ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.OK))
    Post("/friends/requests/anna/decline") ~> auth(chiaraToken) ~> routes ~> check(assert(status == StatusCodes.OK))
    jsonPost("/friends/chiara/messages", write(SendMessagePayload("hi"))) ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.Conflict))

    val lucaEvents = WSProbe()
    WS(s"/events?token=$lucaToken", lucaEvents.flow) ~> routes ~> check {
      jsonPost("/friends/luca/messages", write(SendMessagePayload("ciao luca!"))) ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.OK))
      assert(read[UserEvent](textOf(lucaEvents.expectMessage())).isInstanceOf[DirectMessageEvent])
      Get("/friends/anna/messages") ~> auth(lucaToken) ~> routes ~> check {
        assert(read[Seq[DirectMessage]](responseAs[String]).exists(_.text == "ciao luca!"))
      }
      jsonPost("/friends/luca/invite", write(MatchInvitePayload("duel-99"))) ~> auth(annaToken) ~> routes ~> check(assert(status == StatusCodes.OK))
      assert(read[UserEvent](textOf(lucaEvents.expectMessage())) == MatchInviteEvent("anna", "duel-99"))
      lucaEvents.sendCompletion()
    }
  }

  "ServerMain.withSeedNodesFromEnv" should "override seed-nodes when CLUSTER_SEEDS is provided" in {
    val updated = ServerMain.withSeedNodesFromEnv(ConfigFactory.load(), Some("pekko://ParabellumCluster@node1:2551, pekko://ParabellumCluster@node2:2552"))
    assert(updated.getStringList("pekko.cluster.seed-nodes").asScala.toSeq == Seq("pekko://ParabellumCluster@node1:2551", "pekko://ParabellumCluster@node2:2552"))
  }
