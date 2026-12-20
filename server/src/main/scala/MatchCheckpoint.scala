package it.unibo.parabellum
package server

import controller.{GameState, Team, TeamManager}
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Burden, Obstacle, Piercing, Player, PowerUp, Random as RandomPowerUp, Ricochet, Soldier}
import model.function.Direction
import model.shape.{Circle, Difference, Polygon, Shape}
import snapshot.GameSnapshot
import util.Position

/** A circle stored in the event journal (either an obstacle base shape or an explosion crater). */
final case class CircleData(center: Position, radius: Double) extends CborSerializable

/** Plain-data representation of an [[Obstacle]] and its explosion craters, safe for CBOR persistence. */
final case class ObstacleCheckpoint(
    pos: Position,
    circle: Option[CircleData],
    vertices: Vector[Position],
    holes: Vector[CircleData]
) extends CborSerializable:

  def toObstacle: Obstacle =
    val base: Shape = circle
      .map(c => Circle(c.center, c.radius))
      .getOrElse(Polygon.create(vertices))
    val shape: Shape =
      if holes.isEmpty then base
      else Difference(base, holes.map(h => Circle(h.center, h.radius): Shape).toSet)
    Obstacle(pos, shape)

/** Plain-data representation of a [[PowerUp]], either lying on the map or held by a player. */
final case class PowerUpCheckpoint(kind: String, pos: Position) extends CborSerializable:

  def toPowerUp: PowerUp = kind match
    case "Ricochet" => Ricochet(pos)
    case "Burden"   => Burden(pos)
    case "Random"   => RandomPowerUp(pos)
    case "Piercing" => Piercing(pos)
    case _          => Ricochet(pos)

/** Plain-data representation of a living [[Soldier]]. */
final case class SoldierCheckpoint(
    name: String,
    pos: Position,
    facingDirection: Direction
) extends CborSerializable:

  def toSoldier(owner: String): Soldier =
    Soldier.initSoldier(name, pos, owner, facingDirection)

/** Plain-data representation of a [[Team]], preserving turn rotation and held power-up. */
final case class TeamCheckpoint(
    owner: String,
    heldPowerUp: Option[PowerUpCheckpoint],
    soldiers: Vector[SoldierCheckpoint],
    currentSoldierIndex: Int
) extends CborSerializable:

  def toTeam: Team =
    val player = Player
      .initPlayer(owner, normalImpactEffect())
      .setPowerUp(heldPowerUp.map(_.toPowerUp))
    Team(player, soldiers.map(_.toSoldier(owner)), currentSoldierIndex)

/**
 * Complete resting state of a match between turns, free of closures and safe for CBOR persistence.
 *
 * Persisting the post-turn checkpoint at match start and at the end of every turn guarantees
 * deterministic recovery on any cluster node—even when map generation or the [[RandomPowerUp]]
 * power-up introduced randomness during the turn—without writing to the database on every 16 ms tick.
 */
final case class MatchCheckpoint(
    teams: Vector[TeamCheckpoint],
    currentTeamIndex: Int,
    obstacles: Vector[ObstacleCheckpoint],
    powerUps: Vector[PowerUpCheckpoint]
) extends CborSerializable:

  def toGameState: GameState =
    GameState(
      manager = TeamManager(teams.map(_.toTeam), currentTeamIndex),
      obstacles = obstacles.map(_.toObstacle).toSet,
      powerUps = powerUps.map(_.toPowerUp).toSet,
      projectile = None,
      pendingShot = None
    )

  def toSnapshot: GameSnapshot = GameSnapshot.from(toGameState)

object MatchCheckpoint:

  def from(state: GameState): MatchCheckpoint =
    MatchCheckpoint(
      teams = state.manager.teams.map(teamFrom),
      currentTeamIndex = state.manager.currentIndex,
      obstacles = state.obstacles.toVector.map(obstacleFrom),
      powerUps = state.powerUps.toVector.map(powerUpFrom)
    )

  private def teamFrom(team: Team): TeamCheckpoint =
    TeamCheckpoint(
      owner = team.owner.name,
      heldPowerUp = team.owner.getPowerUp.map(powerUpFrom),
      soldiers = team.soldiers.map(s => SoldierCheckpoint(s.name, s.pos, s.facingDirection)),
      currentSoldierIndex = team.currentIndex
    )

  private def obstacleFrom(obstacle: Obstacle): ObstacleCheckpoint =
    obstacle.shape match
      case diff @ Difference(base, _) =>
        val holes = diff.diffSet.toVector.collect:
          case Circle(center, radius) => CircleData(center, radius)
        baseShapeOf(obstacle.pos, base, holes)
      case basic =>
        baseShapeOf(obstacle.pos, basic, Vector.empty)

  private def baseShapeOf(pos: Position, shape: Shape, holes: Vector[CircleData]): ObstacleCheckpoint =
    shape match
      case Circle(center, radius) => ObstacleCheckpoint(pos, Some(CircleData(center, radius)), Vector.empty, holes)
      case Polygon(vertices)      => ObstacleCheckpoint(pos, None, vertices.toVector, holes)
      case _                      => ObstacleCheckpoint(pos, None, Vector.empty, holes)

  private def powerUpFrom(powerUp: PowerUp): PowerUpCheckpoint =
    val kind = powerUp match
      case _: Ricochet      => "Ricochet"
      case _: Burden        => "Burden"
      case _: RandomPowerUp => "Random"
      case _: Piercing      => "Piercing"
    PowerUpCheckpoint(kind, powerUp.pos)
