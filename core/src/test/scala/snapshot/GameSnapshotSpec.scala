package it.unibo.parabellum
package snapshot

import controller.GameState
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Burden, Obstacle, Piercing, PowerUp, Random as RandomPowerUp, Ricochet}
import model.function.{Direction, Function, Projectile}
import model.shape.Circle
import util.MapBorder.given
import util.Position
import org.scalatest.flatspec.AnyFlatSpec
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}

class GameSnapshotSpec extends AnyFlatSpec:

  private val game: GameState = GameState.init(Seq("a", "b", "c"), 2)
  private val snapshot = GameSnapshot.from(game)

  "A GameSnapshot" should "list the players in turn order" in {
    assert(snapshot.players == Vector("a", "b", "c"))
  }

  it should "describe every soldier with its owner" in {
    assert(snapshot.soldiers.size == 6)
    assert(snapshot.soldiers.groupBy(_.owner).view.mapValues(_.size).toMap == Map("a" -> 2, "b" -> 2, "c" -> 2))
    assert(snapshot.soldiers.map(s => (s.name, s.pos)) == game.manager.soldiers.map(s => (s.name, s.pos)))
    assert(snapshot.soldiers.forall(_.radius > 0))
  }

  it should "say who is playing" in {
    assert(snapshot.turn.soldier == game.manager.current.name)
    assert(snapshot.turn.owner == "a")
    assert(snapshot.turn.suggestedDirection == game.manager.current.facingDirection)
  }

  it should "describe all the obstacles and power-ups of the match" in {
    assert(snapshot.obstacles.size == game.obstacles.size)
    assert(snapshot.powerUps.size == game.powerUps.size)
  }

  it should "have no projectile and no winner when nobody is shooting" in {
    assert(snapshot.projectile.isEmpty)
    assert(snapshot.winner.isEmpty)
  }

  it should "describe a circular obstacle" in {
    val state = game.copy(obstacles = Set(Obstacle.setCircle(Position(1, 2), 3.0)))
    assert(GameSnapshot.from(state).obstacles == Set(ObstacleSnapshot(CircleSnapshot(Position(1, 2), 3.0), Set.empty)))
  }

  it should "describe a polygonal obstacle" in {
    val corners = Seq(Position(-1, -1), Position(1, -1), Position(1, 1), Position(-1, 1))
    val state = game.copy(obstacles = Set(Obstacle.setPolygon(Position(0, 0), corners)))
    GameSnapshot.from(state).obstacles.head match
      case ObstacleSnapshot(PolygonSnapshot(vertices), holes) =>
        assert(vertices.toSet == corners.toSet)
        assert(holes.isEmpty)
      case other => fail(s"a polygon was expected, got $other")
  }

  it should "describe the holes dug by the explosions, and change when a new hole appears" in {
    val obstacle = Obstacle.setCircle(Position(0, 0), 3.0)
    val firstHole = obstacle.addExplosion(Circle(Position(1, 0), 1.0))
    val secondHole = firstHole.addExplosion(Circle(Position(-1, 0), 0.5))

    def snapshotOf(o: Obstacle) = GameSnapshot.from(game.copy(obstacles = Set(o))).obstacles.head

    assert(snapshotOf(obstacle).holes.isEmpty)
    assert(snapshotOf(firstHole).holes == Set(CircleSnapshot(Position(1, 0), 1.0)))
    assert(snapshotOf(secondHole).holes == Set(CircleSnapshot(Position(1, 0), 1.0), CircleSnapshot(Position(-1, 0), 0.5)))
    assert(snapshotOf(obstacle) != snapshotOf(firstHole))
    assert(snapshotOf(firstHole) != snapshotOf(secondHole))
    // an obstacle that has not been touched keeps being described in the same way
    assert(snapshotOf(firstHole) == snapshotOf(firstHole))
  }

  it should "describe every kind of power-up" in {
    val powerUps: Set[PowerUp] = Set(Ricochet(Position(1, 1)), Burden(Position(2, 2)), RandomPowerUp(Position(3, 3)), Piercing(Position(4, 4)))
    val described = GameSnapshot.from(game.copy(powerUps = powerUps)).powerUps
    assert(described.map(_.kind.toString) == Set("Ricochet", "Burden", "Random", "Piercing"))
    assert(described.map(_.pos) == Set(Position(1, 1), Position(2, 2), Position(3, 3), Position(4, 4)))
    assert(described.forall(_.radius == 0.4))
  }

  it should "give the position of the projectile in flight" in {
    val projectile = Projectile.createProjectile(Position(1, 2), Function(x => x), Direction.Positive, normalImpactEffect(), None)
    val described = GameSnapshot.from(game.copy(projectile = Some(projectile)))
    assert(described.projectile == Some(projectile.pos))
  }

  it should "name the winner when only one team is left" in {
    val manager = game.manager.soldiers
      .filterNot(_.name.startsWith("a-"))
      .foldLeft(game.manager)((m, soldier) => m.updateSoldier(soldier)(_ => None))
    val described = GameSnapshot.from(game.copy(manager = manager))
    assert(described.winner == Some("a"))
    assert(described.players == Vector("a"))
    assert(described.soldiers.forall(_.owner == "a"))
  }

  it should "contain only plain data, that survives being serialized" in {
    val state = game.copy(powerUps = Set(Ricochet(Position(1, 1))))
    val original = GameSnapshot.from(state)

    val bytes = ByteArrayOutputStream()
    val out = ObjectOutputStream(bytes)
    out.writeObject(original)
    out.close()
    val copy = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray)).readObject().asInstanceOf[GameSnapshot]

    assert(copy.players == original.players)
    assert(copy.soldiers == original.soldiers)
    assert(copy.obstacles == original.obstacles)
    assert(copy.projectile == original.projectile)
    assert(copy.winner == original.winner)
    assert(copy.turn.toString == original.turn.toString)
    assert(copy.powerUps.map(p => (p.kind.toString, p.pos, p.radius)) == original.powerUps.map(p => (p.kind.toString, p.pos, p.radius)))
  }
