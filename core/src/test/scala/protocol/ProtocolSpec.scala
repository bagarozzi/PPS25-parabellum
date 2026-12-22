package it.unibo.parabellum
package protocol

import controller.GameState
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Burden, Obstacle, Piercing, PowerUp, Random as RandomPowerUp, Ricochet}
import model.function.{Direction, Function, Projectile}
import model.shape.Circle
import snapshot.{GameSnapshot, PowerUpKind}
import util.MapBorder.given
import util.Position
import upickle.default.{read, write}
import org.scalatest.flatspec.AnyFlatSpec

class ProtocolSpec extends AnyFlatSpec:

  private val game = GameState.init(Seq("a", "b", "c"), 2)

  private val busyGame =
    val withHole = Obstacle.setCircle(Position(0, 0), 3.0).addExplosion(Circle(Position(1, 0), 1.0))
    val polygon = Obstacle.setPolygon(Position(10, 5), Seq(Position(9, 4), Position(11, 4), Position(11, 6), Position(9, 6)))
    val powerUps: Set[PowerUp] = Set(Ricochet(Position(1, 1)), Burden(Position(2, 2)), RandomPowerUp(Position(3, 3)), Piercing(Position(4, 4)))
    val projectile = Projectile.createProjectile(Position(1, 2), Function(x => x), Direction.Negative, normalImpactEffect(), None)
    game.copy(obstacles = Set(withHole, polygon), powerUps = powerUps, projectile = Some(projectile))

  private val wonGame =
    val manager = game.manager.soldiers
      .filterNot(_.name.startsWith("a-"))
      .foldLeft(game.manager)((m, soldier) => m.updateSoldier(soldier)(_ => None))
    game.copy(manager = manager)

  "The match protocol" should "round-trip shots, chat, rejections, and full match snapshots as JSON" in {
    val shot = SubmitShot("sin(x) * 2", Direction.Negative)
    assert(Protocol.decodeClientMessage(Protocol.encode(shot)) == Right(shot))
    assert(Protocol.encode(shot).contains("SubmitShot"))

    val chat = SendChat("good luck")
    assert(Protocol.decodeClientMessage(Protocol.encode(chat)) == Right(chat))

    val rejected = ShotRejected("it is not your turn")
    assert(Protocol.decodeServerMessage(Protocol.encode(rejected)) == Right(rejected))

    val broadcast = ChatBroadcast("anna", "hi")
    assert(Protocol.decodeServerMessage(Protocol.encode(broadcast)) == Right(broadcast))

    val busyUpdate = MatchUpdate(GameSnapshot.from(busyGame))
    assert(busyUpdate.snapshot.obstacles.exists(_.holes.nonEmpty))
    assert(busyUpdate.snapshot.powerUps.map(_.kind) == PowerUpKind.values.toSet)
    assert(busyUpdate.snapshot.projectile.isDefined)
    assert(Protocol.decodeServerMessage(Protocol.encode(busyUpdate)) == Right(busyUpdate))

    val initialUpdate = MatchUpdate(GameSnapshot.from(game))
    assert(Protocol.decodeServerMessage(Protocol.encode(initialUpdate)) == Right(initialUpdate))

    val wonUpdate = MatchUpdate(GameSnapshot.from(wonGame))
    assert(wonUpdate.snapshot.winner == Some("a"))
    assert(Protocol.decodeServerMessage(Protocol.encode(wonUpdate)) == Right(wonUpdate))
  }

  it should "refuse malformed text and never mix client and server messages" in {
    assert(Protocol.decodeClientMessage("this is not json").isLeft)
    assert(Protocol.decodeClientMessage("""{"$type":"Teleport"}""").isLeft)
    assert(Protocol.decodeClientMessage("""{"$type":"SubmitShot","expression":"x"}""").isLeft)
    assert(Protocol.decodeClientMessage("").isLeft)
    assert(Protocol.decodeClientMessage(Protocol.encode(ShotRejected("no"))).isLeft)
    assert(Protocol.decodeServerMessage(Protocol.encode(SubmitShot("x", Direction.Positive))).isLeft)
  }

  "AccountRules and MatchIds" should "validate usernames, passwords, and match IDs" in {
    assert(Seq("anna", "luca_99", "a-b", "x" * 32, "abc").forall(AccountRules.isValidUsername))
    assert(Seq("ab", "x" * 33, "Anna", "a b", "a/b", "anna!", "").forall(!AccountRules.isValidUsername(_)))
    assert(AccountRules.normalize("  Anna ") == "anna")

    assert(AccountRules.isValidPassword("12345678") && AccountRules.isValidPassword("x" * 128))
    assert(!AccountRules.isValidPassword("1234567") && !AccountRules.isValidPassword("x" * 129))

    assert(Seq("match-1", "Match_2", "a", "A-b_9", "x" * 64).forall(MatchIds.isValid))
    assert(Seq("", "x" * 65, "a b", "a/b", "a?b", "a%20b", "\u00e9").forall(!MatchIds.isValid(_)))
  }

  "Account and cluster DTOs" should "round-trip as JSON" in {
    val creds = AccountCredentials("anna", "a good password")
    assert(read[AccountCredentials](write(creds)) == creds)
    assert(read[LoginReply](write(LoginReply("tok"))) == LoginReply("tok"))
    val friends = FriendsSnapshot(Seq("luca"), Seq("marco"), Seq("sara"))
    assert(read[FriendsSnapshot](write(friends)) == friends)
    val dm = DirectMessage("anna", "luca", "ciao", 123456L)
    assert(read[DirectMessage](write(dm)) == dm)
    assert(read[SendMessagePayload](write(SendMessagePayload("hello"))) == SendMessagePayload("hello"))
    assert(read[MatchInvitePayload](write(MatchInvitePayload("duel-1"))) == MatchInvitePayload("duel-1"))
    for ev <- Seq[UserEvent](FriendsChanged(), DirectMessageEvent(dm), MatchInviteEvent("anna", "duel-1")) do
      assert(read[UserEvent](write(ev)) == ev)
    val cs = ClusterStatusSnapshot("n1", "Up", Some("n1"), Seq("n1", "n2"), Seq.empty)
    assert(read[ClusterStatusSnapshot](write(cs)) == cs)
  }
