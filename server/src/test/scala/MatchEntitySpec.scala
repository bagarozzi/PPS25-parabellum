package it.unibo.parabellum
package server

import controller.{GameState, MatchEngine, Team, TeamManager}
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Obstacle, Piercing, Player, Ricochet, Soldier}
import model.function.Direction
import model.shape.Circle
import protocol.{MatchUpdate, Protocol}
import snapshot.GameSnapshot
import util.Position
import util.MapBorder.given
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.persistence.testkit.scaladsl.EventSourcedBehaviorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

class MatchEntitySpec extends AnyFlatSpec with BeforeAndAfterAll:

  // In-memory journal + snapshot store + real Jackson CBOR serialization checks for commands, events, and state
  private val testKit =
    ActorTestKit(
      EventSourcedBehaviorTestKit.config.withFallback(
        ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
      )
    )

  private val nextMatchId = new AtomicInteger(0)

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
  private class Fixture(
      newEngine: (Seq[String], Int) => MatchEngine = MatchEntity.defaultEngine,
      val matchId: String = s"match-${nextMatchId.incrementAndGet()}",
      val node: String = "test-node"
  ):
    private val updates = testKit.createTestProbe[String]()
    private val results = testKit.createTestProbe[MatchEntity.CommandResult]()
    private val snapshots = testKit.createTestProbe[MatchEntity.SnapshotReply]()
    private val entity = testKit.spawn(MatchEntity.withPublisher(matchId, node, json => updates.ref ! json, newEngine))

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

    def killEntity(): Unit = testKit.stop(entity)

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

  it should "recover the exact persisted turn on another node after a crash" in {
    val sharedMatchId = s"persisted-match-${nextMatchId.incrementAndGet()}"
    val node1 = new Fixture(threeTeams, matchId = sharedMatchId, node = "node-1")
    assert(node1.start(Seq("a", "b", "c")) == MatchEntity.CommandResult.Accepted)
    assert(node1.shoot("a", "0", Direction.Positive) == MatchEntity.CommandResult.Accepted)

    val turnTwo = node1.updatesUntil(_.turn.owner == "b")
    assert(turnTwo.projectile.isEmpty)

    // Simulate node-1 crashing and node-2 recovering the same sharded entity from the event journal
    node1.killEntity()
    val node2 = new Fixture(threeTeams, matchId = sharedMatchId, node = "node-2")

    val recoveredReply = node2.snapshot()
    assert(recoveredReply.node == "node-2")
    val recoveredSnapshot = decode(recoveredReply.update.getOrElse(fail("expected recovered match state")))
    assert(recoveredSnapshot == turnTwo)
    assert(recoveredSnapshot.turn.owner == "b")

    // Turn enforcement continues seamlessly on node-2
    assert(refusalOf(node2.shoot("a")).contains("not your turn"))
    assert(node2.shoot("b", "0", Direction.Negative) == MatchEntity.CommandResult.Accepted)
    val turnThree = node2.updatesUntil(_.turn.owner == "c")
    assert(turnThree.turn.owner == "c")
  }

  it should "recover a finished match with its winner after a node restart" in {
    val sharedMatchId = s"finished-match-${nextMatchId.incrementAndGet()}"
    val node1 = new Fixture(duel, matchId = sharedMatchId, node = "node-1")
    node1.start(Seq("a", "b"))
    node1.shoot("a")
    node1.updatesUntil(_.winner.contains("a"))

    node1.killEntity()
    val node2 = new Fixture(duel, matchId = sharedMatchId, node = "node-2")

    val reply = node2.snapshot()
    assert(reply.node == "node-2")
    assert(decode(reply.update.getOrElse(fail("expected finished state"))).winner.contains("a"))
    assert(refusalOf(node2.shoot("a")).contains("over"))
  }

  "MatchCheckpoint" should "faithfully round-trip obstacles with craters, power-ups, and team turn indices" in {
    val damagedCircle = Obstacle.setCircle(Position(0, 0), 2.0).addExplosion(Circle(Position(0.5, 0.5), 0.5))
    val damagedPoly = Obstacle
      .setPolygon(Position(3, 3), Seq(Position(2, 2), Position(4, 2), Position(3, 4)))
      .addExplosion(Circle(Position(3, 2.5), 0.2))
    val pA = Player.initPlayer("anna", normalImpactEffect()).setPowerUp(Some(Piercing(Position(1, 1))))
    val pB = Player.initPlayer("luca", normalImpactEffect())
    val teamA = Team(
      pA,
      Vector(
        Soldier.initSoldier("anna-1", Position(-6, 1), "anna", Direction.Positive),
        Soldier.initSoldier("anna-2", Position(-6, -1), "anna", Direction.Positive)
      ),
      currentIndex = 1
    )
    val teamB = Team(
      pB,
      Vector(Soldier.initSoldier("luca-1", Position(6, 0), "luca", Direction.Negative)),
      currentIndex = 0
    )
    val original = GameState(
      manager = TeamManager(Vector(teamA, teamB), currentIndex = 1),
      obstacles = Set(damagedCircle, damagedPoly),
      powerUps = Set(Ricochet(Position(0, 4))),
      projectile = None,
      pendingShot = None
    )

    val checkpoint = MatchCheckpoint.from(original)
    val restored = checkpoint.toGameState

    assert(GameSnapshot.from(restored) == GameSnapshot.from(original))
    assert(restored.manager.currentIndex == 1)
    assert(restored.manager.teams.head.currentIndex == 1)
    assert(restored.manager.teams.head.owner.getPowerUp.isDefined)
  }
