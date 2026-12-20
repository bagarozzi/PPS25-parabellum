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
import org.scalatest.flatspec.AnyFlatSpec

class ProtocolSpec extends AnyFlatSpec:

  private val game = GameState.init(Seq("a", "b", "c"), 2)

  // a match that has a bit of everything: holes, polygons, every kind of power-up, a projectile in flight
  private val busyGame =
    val withHole = Obstacle.setCircle(Position(0, 0), 3.0).addExplosion(Circle(Position(1, 0), 1.0))
    val polygon = Obstacle.setPolygon(Position(10, 5), Seq(Position(9, 4), Position(11, 4), Position(11, 6), Position(9, 6)))
    val powerUps: Set[PowerUp] = Set(Ricochet(Position(1, 1)), Burden(Position(2, 2)), RandomPowerUp(Position(3, 3)), Piercing(Position(4, 4)))
    val projectile = Projectile.createProjectile(Position(1, 2), Function(x => x), Direction.Negative, normalImpactEffect(), None)
    game.copy(obstacles = Set(withHole, polygon), powerUps = powerUps, projectile = Some(projectile))

  // a match that is over: only the first team is left
  private val wonGame =
    val manager = game.manager.soldiers
      .filterNot(_.name.startsWith("a-"))
      .foldLeft(game.manager)((m, soldier) => m.updateSoldier(soldier)(_ => None))
    game.copy(manager = manager)

  "The protocol" should "carry the shot of a player" in {
    val message = SubmitShot("sin(x) * 2", Direction.Negative)
    assert(Protocol.decodeClientMessage(Protocol.encode(message)) == Right(message))
  }

  it should "write messages that a person can read" in {
    val json = Protocol.encode(SubmitShot("x", Direction.Positive))
    assert(json.contains("SubmitShot"))
    assert(json.contains("Positive"))
  }

  it should "carry the reason why a shot has been rejected" in {
    val message = ShotRejected("it is not your turn")
    assert(Protocol.decodeServerMessage(Protocol.encode(message)) == Right(message))
  }

  it should "carry the snapshot of a match, whatever it contains" in {
    val update = MatchUpdate(GameSnapshot.from(busyGame))

    // the test is only meaningful if the snapshot really has all these things
    assert(update.snapshot.obstacles.exists(_.holes.nonEmpty))
    assert(update.snapshot.powerUps.map(_.kind) == PowerUpKind.values.toSet)
    assert(update.snapshot.projectile.isDefined)

    assert(Protocol.decodeServerMessage(Protocol.encode(update)) == Right(update))
  }

  it should "carry the snapshot of a match that has no projectile and no winner" in {
    val update = MatchUpdate(GameSnapshot.from(game))
    assert(update.snapshot.projectile.isEmpty && update.snapshot.winner.isEmpty)
    assert(Protocol.decodeServerMessage(Protocol.encode(update)) == Right(update))
  }

  it should "carry the snapshot of a match that is over" in {
    val update = MatchUpdate(GameSnapshot.from(wonGame))
    assert(update.snapshot.winner == Some("a"))
    assert(Protocol.decodeServerMessage(Protocol.encode(update)) == Right(update))
  }

  it should "refuse text that is not a message, instead of failing" in {
    assert(Protocol.decodeClientMessage("this is not json").isLeft)
    assert(Protocol.decodeClientMessage("""{"$type":"Teleport"}""").isLeft)
    assert(Protocol.decodeClientMessage("""{"$type":"SubmitShot","expression":"x"}""").isLeft)
    assert(Protocol.decodeClientMessage("").isLeft)
  }

  it should "not mix up the messages of the clients with those of the server" in {
    assert(Protocol.decodeClientMessage(Protocol.encode(ShotRejected("no"))).isLeft)
    assert(Protocol.decodeServerMessage(Protocol.encode(SubmitShot("x", Direction.Positive))).isLeft)
  }
