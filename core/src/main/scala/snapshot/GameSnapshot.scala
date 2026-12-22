package it.unibo.parabellum
package snapshot

import controller.GameState
import model.entity.{Burden, Obstacle, Piercing, PowerUp, Random as RandomPowerUp, Ricochet, Soldier}
import model.function.Direction
import model.shape.{Circle, Difference, Polygon, Shape}
import util.Position
import upickle.default.ReadWriter

/** Plain-data representation of a match, ready for JSON serialization and client rendering. */
sealed trait ShapeSnapshot derives ReadWriter
case class CircleSnapshot(center: Position, radius: Double) extends ShapeSnapshot derives ReadWriter
case class PolygonSnapshot(vertices: Vector[Position]) extends ShapeSnapshot derives ReadWriter
case class ObstacleSnapshot(shape: ShapeSnapshot, holes: Set[CircleSnapshot]) derives ReadWriter
case class SoldierSnapshot(name: String, owner: String, pos: Position, radius: Double) derives ReadWriter

enum PowerUpKind derives ReadWriter:
  case Ricochet, Burden, Random, Piercing

case class PowerUpSnapshot(kind: PowerUpKind, pos: Position, radius: Double) derives ReadWriter
case class TurnSnapshot(soldier: String, owner: String, suggestedDirection: Direction) derives ReadWriter

case class GameSnapshot(
    players: Vector[String],
    soldiers: Set[SoldierSnapshot],
    obstacles: Set[ObstacleSnapshot],
    powerUps: Set[PowerUpSnapshot],
    projectile: Option[Position],
    turn: TurnSnapshot,
    winner: Option[String]
) derives ReadWriter

object GameSnapshot:

  def from(state: GameState): GameSnapshot =
    val m = state.manager
    GameSnapshot(
      players = m.teams.map(_.owner.name),
      soldiers = m.teams.flatMap(t => t.soldiers.flatMap(soldierSnapshot(t.owner.name, _))).toSet,
      obstacles = state.obstacles.flatMap(obstacleSnapshot),
      powerUps = state.powerUps.flatMap(powerUpSnapshot),
      projectile = state.projectile.map(_.pos),
      turn = TurnSnapshot(m.current.name, m.currentPlayer.name, m.current.facingDirection),
      winner = state.winner.map(_.name)
    )

  private def soldierSnapshot(owner: String, s: Soldier): Option[SoldierSnapshot] = s.shape match
    case Circle(_, radius) => Some(SoldierSnapshot(s.name, owner, s.pos, radius))
    case _                 => None

  private def obstacleSnapshot(o: Obstacle): Option[ObstacleSnapshot] = o.shape match
    case diff @ Difference(base, _) =>
      val holes = diff.diffSet.collect { case Circle(c, r) => CircleSnapshot(c, r) }
      shapeSnapshot(base).map(ObstacleSnapshot(_, holes))
    case basic =>
      shapeSnapshot(basic).map(ObstacleSnapshot(_, Set.empty))

  private def shapeSnapshot(shape: Shape): Option[ShapeSnapshot] = shape match
    case Circle(c, r)      => Some(CircleSnapshot(c, r))
    case Polygon(vertices) => Some(PolygonSnapshot(vertices.toVector))
    case _                 => None

  private def powerUpSnapshot(p: PowerUp): Option[PowerUpSnapshot] = p.shape match
    case Circle(_, radius) => Some(PowerUpSnapshot(kindOf(p), p.pos, radius))
    case _                 => None

  private def kindOf(p: PowerUp): PowerUpKind = p match
    case _: Ricochet      => PowerUpKind.Ricochet
    case _: Burden        => PowerUpKind.Burden
    case _: RandomPowerUp => PowerUpKind.Random
    case _: Piercing      => PowerUpKind.Piercing
