package it.unibo.parabellum
package snapshot

import controller.GameState
import model.entity.{Burden, Obstacle, Piercing, PowerUp, Random as RandomPowerUp, Ricochet, Soldier}
import model.function.Direction
import model.shape.{Circle, Difference, Polygon, Shape}
import util.Position
import upickle.default.ReadWriter

/*
 * The snapshot is a description of a match that contains only plain data (numbers, names, collections):
 * no functions and no behaviour. It holds everything a client needs to draw the match, and nothing more,
 * so it can be compared, copied and, in the future, sent over the network.
 */

/** A shape that can be drawn. */
sealed trait ShapeSnapshot derives ReadWriter

/** A circle, in world coordinates. */
case class CircleSnapshot(center: Position, radius: Double) extends ShapeSnapshot derives ReadWriter

/** A polygon, in world coordinates. */
case class PolygonSnapshot(vertices: Vector[Position]) extends ShapeSnapshot derives ReadWriter

/**
 * An obstacle: its shape minus the holes left by the explosions.
 * Two snapshots of the same obstacle are equal until a new explosion digs a hole in it.
 */
case class ObstacleSnapshot(shape: ShapeSnapshot, holes: Set[CircleSnapshot]) derives ReadWriter

/**
 * A soldier that is still alive.
 * @param name   the name of the soldier, that identifies it in the match
 * @param owner  the name of the player that controls the soldier
 * @param pos    the position of the soldier
 * @param radius the radius of the soldier
 */
case class SoldierSnapshot(name: String, owner: String, pos: Position, radius: Double) derives ReadWriter

/** The kinds of power-up that can be found on the map. */
enum PowerUpKind derives ReadWriter:
  case Ricochet, Burden, Random, Piercing

/** A power-up lying on the map. */
case class PowerUpSnapshot(kind: PowerUpKind, pos: Position, radius: Double) derives ReadWriter

/**
 * Who is playing.
 * @param soldier            the name of the soldier that is about to shoot
 * @param owner              the name of the player that controls that soldier
 * @param suggestedDirection the direction proposed to the player: he can still shoot in the opposite one
 */
case class TurnSnapshot(soldier: String, owner: String, suggestedDirection: Direction) derives ReadWriter

/**
 * Everything a client needs to draw a match at a given instant.
 * @param players    the players that are still in the match, in turn order
 * @param soldiers   the soldiers that are still alive
 * @param obstacles  the obstacles on the map
 * @param powerUps   the power-ups on the map
 * @param projectile the position of the projectile in flight, if any
 * @param turn       who is playing
 * @param winner     the name of the winner, if the match is over
 */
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

  /**
   * Describes a [[GameState]] with plain data.
   * @param state the state of the match
   * @return the snapshot of the match
   */
  def from(state: GameState): GameSnapshot =
    val manager = state.manager
    GameSnapshot(
      players = manager.teams.map(_.owner.name),
      soldiers = manager.teams.flatMap(team => team.soldiers.flatMap(soldierSnapshot(team.owner.name, _))).toSet,
      obstacles = state.obstacles.flatMap(obstacleSnapshot),
      powerUps = state.powerUps.flatMap(powerUpSnapshot),
      projectile = state.projectile.map(_.pos),
      turn = TurnSnapshot(manager.current.name, manager.currentPlayer.name, manager.current.facingDirection),
      winner = state.winner.map(_.name)
    )

  // soldiers are always circles (see Soldier.initSoldier)
  private def soldierSnapshot(owner: String, soldier: Soldier): Option[SoldierSnapshot] = soldier.shape match
    case Circle(_, radius) => Some(SoldierSnapshot(soldier.name, owner, soldier.pos, radius))
    case _ => None

  private def obstacleSnapshot(obstacle: Obstacle): Option[ObstacleSnapshot] = obstacle.shape match
    case diff @ Difference(base, _) =>
      val holes = diff.diffSet.collect:
        case Circle(center, radius) => CircleSnapshot(center, radius)
      shapeSnapshot(base).map(ObstacleSnapshot(_, holes))
    case basic =>
      shapeSnapshot(basic).map(ObstacleSnapshot(_, Set.empty))

  private def shapeSnapshot(shape: Shape): Option[ShapeSnapshot] = shape match
    case Circle(center, radius) => Some(CircleSnapshot(center, radius))
    case Polygon(vertices) => Some(PolygonSnapshot(vertices.toVector))
    case _ => None

  private def powerUpSnapshot(powerUp: PowerUp): Option[PowerUpSnapshot] = powerUp.shape match
    case Circle(_, radius) => Some(PowerUpSnapshot(kindOf(powerUp), powerUp.pos, radius))
    case _ => None

  private def kindOf(powerUp: PowerUp): PowerUpKind = powerUp match
    case _: Ricochet => PowerUpKind.Ricochet
    case _: Burden => PowerUpKind.Burden
    case _: RandomPowerUp => PowerUpKind.Random
    case _: Piercing => PowerUpKind.Piercing
