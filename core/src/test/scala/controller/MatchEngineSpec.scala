package it.unibo.parabellum
package controller

import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Player, Soldier}
import model.function.Direction
import util.MapBorder.given
import util.Position
import org.scalatest.flatspec.AnyFlatSpec

class MatchEngineSpec extends AnyFlatSpec:

  // a projectile moves of about 0.17 units in a step: far less than the diameter of a soldier
  private val Dt = 10.0
  private val MaxSteps = 100_000

  private def team(owner: String, x: Double, y: Double): Team =
    val soldier = Soldier.initSoldier(s"$owner-1", Position(x, y), owner, Direction.Positive)
    Team(Player.initPlayer(owner, normalImpactEffect()), Vector(soldier), 0)

  // a map with no obstacles nor power-ups: a shot can only hit a soldier or a border
  private def engineWith(teams: Team*): MatchEngine =
    MatchEngine(GameState(TeamManager(teams.toVector, 0), Set.empty, Set.empty, None, None))

  private def shoot(engine: MatchEngine, expression: String, direction: Direction): MatchEngine =
    engine.submit(expression, direction).getOrElse(fail(s"'$expression' should be a valid function"))

  private def advanceUntil(start: MatchEngine)(done: MatchEngine => Boolean): MatchEngine =
    Iterator.iterate(start)(_.advance(Dt)).take(MaxSteps).find(done).getOrElse(fail("the expected situation was never reached"))

  // a is at the left, b and c at the right: a shot of a along the line y = 0 hits whoever is at y = 0
  private def threeTeams(bY: Double, cY: Double): MatchEngine =
    engineWith(team("a", -5, 0), team("b", 5, bY), team("c", 5, cY))

  "A MatchEngine" should "leave the match as it is while nobody shoots" in {
    val later = (1 to 100).foldLeft(threeTeams(10, -10))((engine, _) => engine.advance(Dt))
    assert(later.state.projectile.isEmpty)
    assert(later.snapshot.turn.owner == "a")
    assert(later.winner.isEmpty)
  }

  it should "reject an expression that is not a function" in {
    val engine = threeTeams(10, -10)
    assert(engine.submit("2 * (x", Direction.Positive).isLeft)
    assert(engine.submit("", Direction.Positive).isLeft)
  }

  it should "keep a valid shot waiting until the match advances" in {
    val queued = shoot(threeTeams(10, -10), "sin(x)", Direction.Positive)
    assert(queued.requestedShot.isDefined)
    assert(queued.state.projectile.isEmpty)
  }

  it should "fire the waiting shot when the match advances" in {
    val flying = shoot(threeTeams(10, -10), "sin(x)", Direction.Positive).advance(Dt)
    assert(flying.state.projectile.isDefined)
    assert(flying.requestedShot.isEmpty)
    assert(flying.snapshot.projectile == flying.state.projectile.map(_.pos))
  }

  it should "send the projectile in the direction chosen by the player" in {
    val start = threeTeams(10, -10)

    def xAfterTwoSteps(direction: Direction): Double =
      shoot(start, "0", direction).advance(Dt).advance(Dt).state.projectile.get.pos.x

    assert(xAfterTwoSteps(Direction.Positive) > -5)
    assert(xAfterTwoSteps(Direction.Negative) < -5)
  }

  it should "pass the turn when the projectile has ended its flight" in {
    val flying = shoot(threeTeams(10, -10), "0", Direction.Positive).advance(Dt)
    assert(flying.state.projectile.isDefined)

    val landed = advanceUntil(flying)(_.state.projectile.isEmpty)
    assert(landed.snapshot.turn.owner == "b")
    assert(landed.snapshot.players == Vector("a", "b", "c"))
    assert(landed.winner.isEmpty)
  }

  it should "eliminate the enemy hit by the projectile and pass the turn to the next player" in {
    val flying = shoot(threeTeams(0, 10), "0", Direction.Positive).advance(Dt)

    val landed = advanceUntil(flying)(_.state.projectile.isEmpty)
    assert(landed.snapshot.players == Vector("a", "c"))
    assert(landed.snapshot.turn.owner == "c")
    assert(landed.winner.isEmpty)
  }

  it should "have a winner when only one team is left" in {
    val duel = engineWith(team("a", -5, 0), team("b", 5, 0))
    val flying = shoot(duel, "0", Direction.Positive).advance(Dt)
    assert(flying.winner.isEmpty)

    val won = advanceUntil(flying)(_.winner.isDefined)
    assert(won.winner == Some("a"))
    assert(won.snapshot.winner == Some("a"))
  }
