package it.unibo.parabellum
package server

import controller.{GameState, MatchEngine, Team, TeamManager}
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Player, Soldier}
import model.function.Direction
import protocol.{MatchUpdate, Protocol}
import snapshot.GameSnapshot
import util.Position
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.duration.*

class MatchEntitySpec extends AnyFlatSpec with BeforeAndAfterAll:

  // a plain local actor system: the behavior of an entity can be tested without a cluster
  private val testKit =
    ActorTestKit(ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load()))

  override def afterAll(): Unit = testKit.shutdownTestKit()

  // the updates are produced by a real timer, and a projectile needs a couple of seconds to cross the map
  private val Patience = 15.seconds

  private def team(owner: String, x: Double, y: Double): Team =
    val soldier = Soldier.initSoldier(s"$owner-1", Position(x, y), owner, Direction.Positive)
    Team(Player.initPlayer(owner, normalImpactEffect()), Vector(soldier), 0)

  // a map with no obstacles nor power-ups, whatever the players of the match are
  private def fixedMap(teams: Team*): (Seq[String], Int) => MatchEngine =
    (_, _) => MatchEngine(GameState(TeamManager(teams.toVector, 0), Set.empty, Set.empty, None, None))

  // a is on the left, b and c on the right: a flat shot of a hits nobody
  private val threeTeams = fixedMap(team("a", -5, 0), team("b", 5, 10), team("c", 5, -10))

  // a flat shot of a hits b
  private val duel = fixedMap(team("a", -5, 0), team("b", 5, 0))

  /** An entity under test, with what is needed to talk to it and to listen to the updates it publishes. */
  private class Fixture(newEngine: (Seq[String], Int) => MatchEngine = MatchEntity.defaultEngine):
    private val updates = testKit.createTestProbe[String]()
    private val results = testKit.createTestProbe[MatchEntity.CommandResult]()
    private val snapshots = testKit.createTestProbe[MatchEntity.SnapshotReply]()
    private val entity = testKit.spawn(MatchEntity.withPublisher("match-1", "test-node", json => updates.ref ! json, newEngine))

    def start(players: Seq[String], soldiers: Int = 1): MatchEntity.CommandResult =
      entity ! MatchEntity.Start(players, soldiers, results.ref)
      results.receiveMessage()

    def shoot(player: String, expression: String = "0", direction: Direction = Direction.Positive): MatchEntity.CommandResult =
      entity ! MatchEntity.Shoot(player, expression, direction, results.ref)
      results.receiveMessage()

    def snapshot(): MatchEntity.SnapshotReply =
      entity ! MatchEntity.GetSnapshot(snapshots.ref)
      snapshots.receiveMessage()

    def nextUpdate(): GameSnapshot = decode(updates.receiveMessage(Patience))

    def updatesUntil(condition: GameSnapshot => Boolean): GameSnapshot =
      Iterator.continually(nextUpdate()).find(condition).getOrElse(fail("the expected update never came"))

    def expectNoMoreUpdates(): Unit = updates.expectNoMessage(300.millis)

  private def decode(json: String): GameSnapshot =
    Protocol.decodeServerMessage(json) match
      case Right(MatchUpdate(snapshot)) => snapshot
      case other => fail(s"a MatchUpdate was expected, got $other")

  private def refusalOf(result: MatchEntity.CommandResult): String =
    result.refusal.getOrElse(fail("the command should have been refused"))

  "A MatchEntity" should "refuse the shots, and have nothing to show, before the match starts" in {
    val f = new Fixture()
    assert(refusalOf(f.shoot("a")).contains("not started"))
    assert(f.snapshot() == MatchEntity.SnapshotReply("test-node", None))
  }

  it should "refuse a match that cannot be played, and stay ready to start a proper one" in {
    val f = new Fixture()
    assert(f.start(Seq("a"), 1).refusal.isDefined)
    assert(f.start(Seq("a", "a"), 1).refusal.isDefined)
    assert(f.start(Seq("a", " "), 1).refusal.isDefined)
    assert(f.start(Seq("a", "b", "c", "d", "e"), 1).refusal.isDefined)
    assert(f.start(Seq("a", "b"), 0).refusal.isDefined)
    assert(f.start(Seq("a", "b"), MatchEntity.MaxSoldiersPerTeam + 1).refusal.isDefined)
    assert(f.start(Seq("a", "b"), 1) == MatchEntity.CommandResult.Accepted)
  }

  it should "publish the first snapshot when the match starts" in {
    val f = new Fixture()
    assert(f.start(Seq("anna", "luca"), 2) == MatchEntity.CommandResult.Accepted)

    val first = f.nextUpdate()
    assert(first.players == Vector("anna", "luca"))
    assert(first.soldiers.size == 4)
    assert(first.turn.owner == "anna")
    assert(first.projectile.isEmpty && first.winner.isEmpty)
  }

  it should "refuse to start a match twice" in {
    val f = new Fixture()
    f.start(Seq("a", "b"))
    assert(refusalOf(f.start(Seq("a", "b"))).contains("already started"))
  }

  it should "tell how the match is going to who asks" in {
    val f = new Fixture()
    f.start(Seq("anna", "luca"), 2)

    val reply = f.snapshot()
    assert(reply.node == "test-node")
    assert(decode(reply.update.getOrElse(fail("the match has started"))).players == Vector("anna", "luca"))
  }

  it should "refuse the shot of a player who is not the one of the turn" in {
    val f = new Fixture(duel)
    f.start(Seq("a", "b"))
    assert(refusalOf(f.shoot("b")).contains("not your turn"))
    assert(refusalOf(f.shoot("somebody else")).contains("not your turn"))
  }

  it should "refuse a shot that is not a function, saying why" in {
    val f = new Fixture(duel)
    f.start(Seq("a", "b"))
    assert(refusalOf(f.shoot("a", "2 * (x")).nonEmpty)
    // the player can try again
    assert(f.shoot("a", "0") == MatchEntity.CommandResult.Accepted)
  }

  it should "accept the shot of the player of the turn and publish the projectile on its way" in {
    val f = new Fixture(threeTeams)
    f.start(Seq("a", "b", "c"))
    assert(f.shoot("a") == MatchEntity.CommandResult.Accepted)

    val flying = f.updatesUntil(_.projectile.isDefined)
    assert(flying.turn.owner == "a")
  }

  it should "refuse a second shot while the first one is on its way" in {
    val f = new Fixture(threeTeams)
    f.start(Seq("a", "b", "c"))
    f.shoot("a")
    assert(refusalOf(f.shoot("a")).contains("projectile"))
  }

  it should "pass the turn when the projectile lands" in {
    val f = new Fixture(threeTeams)
    f.start(Seq("a", "b", "c"))
    f.shoot("a")

    val landed = f.updatesUntil(_.turn.owner == "b")
    assert(landed.projectile.isEmpty)
    assert(landed.players == Vector("a", "b", "c"))
    assert(landed.winner.isEmpty)

    // and now it is b who can shoot, while a cannot
    assert(refusalOf(f.shoot("a")).contains("not your turn"))
    assert(f.shoot("b") == MatchEntity.CommandResult.Accepted)
  }

  it should "finish the match with a winner when only one team is left" in {
    val f = new Fixture(duel)
    f.start(Seq("a", "b"))
    f.shoot("a")

    val over = f.updatesUntil(_.winner.isDefined)
    assert(over.winner == Some("a"))
    assert(over.players == Vector("a"))

    assert(refusalOf(f.shoot("a")).contains("over"))
    assert(refusalOf(f.start(Seq("a", "b"))).contains("over"))
    f.expectNoMoreUpdates()

    val reply = f.snapshot()
    assert(decode(reply.update.getOrElse(fail("the match has been played"))).winner == Some("a"))
  }

  it should "not publish anything while nothing happens" in {
    val f = new Fixture(threeTeams)
    f.start(Seq("a", "b", "c"))
    f.nextUpdate()
    f.expectNoMoreUpdates()
  }
