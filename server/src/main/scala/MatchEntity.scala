package it.unibo.parabellum
package server

import controller.{GameState, MatchEngine, Team, TeamManager}
import model.collision.ImpactEffect.normalImpactEffect
import model.entity.{Burden, Obstacle, Piercing, Player, PowerUp, Random as RandomPowerUp, Ricochet, Soldier}
import model.function.{Direction, ParsingError}
import model.shape.{Circle, Difference, Polygon, Shape}
import protocol.{ChatBroadcast, MatchUpdate, Protocol}
import snapshot.GameSnapshot
import util.{MapGenerator, Position}
import util.MapBorder.given
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, EntityTypeKey}
import org.apache.pekko.persistence.typed.{PersistenceId, RecoveryCompleted}
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EventSourcedBehavior, RetentionCriteria}
import org.apache.pekko.util.Timeout
import scala.concurrent.Future
import scala.concurrent.duration.*

// ---------------------------------------------------------------- CBOR-safe per-turn checkpoint

final case class CircleData(center: Position, radius: Double) extends CborSerializable

final case class ObstacleCheckpoint(pos: Position, circle: Option[CircleData], vertices: Vector[Position], holes: Vector[CircleData])
    extends CborSerializable:
  def toObstacle: Obstacle =
    val base: Shape = circle.map(c => Circle(c.center, c.radius)).getOrElse(Polygon.create(vertices))
    Obstacle(pos, if holes.isEmpty then base else Difference(base, holes.map(h => Circle(h.center, h.radius): Shape).toSet))

final case class PowerUpCheckpoint(kind: String, pos: Position) extends CborSerializable:
  def toPowerUp: PowerUp = kind match
    case "Burden"   => Burden(pos)
    case "Random"   => RandomPowerUp(pos)
    case "Piercing" => Piercing(pos)
    case _          => Ricochet(pos)

final case class SoldierCheckpoint(name: String, pos: Position, facingDirection: Direction) extends CborSerializable:
  def toSoldier(owner: String): Soldier = Soldier.initSoldier(name, pos, owner, facingDirection)

final case class TeamCheckpoint(owner: String, heldPowerUp: Option[PowerUpCheckpoint], soldiers: Vector[SoldierCheckpoint], currentSoldierIndex: Int)
    extends CborSerializable:
  def toTeam: Team =
    Team(Player.initPlayer(owner, normalImpactEffect()).setPowerUp(heldPowerUp.map(_.toPowerUp)), soldiers.map(_.toSoldier(owner)), currentSoldierIndex)

/** Plain-data resting state of a match between turns for deterministic CBOR event-sourced recovery. */
final case class MatchCheckpoint(
    teams: Vector[TeamCheckpoint],
    currentTeamIndex: Int,
    obstacles: Vector[ObstacleCheckpoint],
    powerUps: Vector[PowerUpCheckpoint]
) extends CborSerializable:
  def toGameState: GameState =
    GameState(TeamManager(teams.map(_.toTeam), currentTeamIndex), obstacles.map(_.toObstacle).toSet, powerUps.map(_.toPowerUp).toSet, None, None)
  def toSnapshot: GameSnapshot = GameSnapshot.from(toGameState)

object MatchCheckpoint:
  def from(state: GameState): MatchCheckpoint =
    MatchCheckpoint(
      teams = state.manager.teams.map(t =>
        TeamCheckpoint(t.owner.name, t.owner.getPowerUp.map(powerUpFrom), t.soldiers.map(s => SoldierCheckpoint(s.name, s.pos, s.facingDirection)), t.currentIndex)
      ),
      currentTeamIndex = state.manager.currentIndex,
      obstacles = state.obstacles.toVector.map(obstacleFrom),
      powerUps = state.powerUps.toVector.map(powerUpFrom)
    )

  private def obstacleFrom(o: Obstacle): ObstacleCheckpoint =
    val (base, holes) = o.shape match
      case diff @ Difference(b, _) => (b, diff.diffSet.toVector.collect { case Circle(c, r) => CircleData(c, r) })
      case basic                   => (basic, Vector.empty)
    base match
      case Circle(c, r)      => ObstacleCheckpoint(o.pos, Some(CircleData(c, r)), Vector.empty, holes)
      case Polygon(vertices) => ObstacleCheckpoint(o.pos, None, vertices.toVector, holes)
      case _                 => ObstacleCheckpoint(o.pos, None, Vector.empty, holes)

  private def powerUpFrom(p: PowerUp): PowerUpCheckpoint =
    val kind = p match
      case _: Ricochet      => "Ricochet"
      case _: Burden        => "Burden"
      case _: RandomPowerUp => "Random"
      case _: Piercing      => "Piercing"
    PowerUpCheckpoint(kind, p.pos)

// ---------------------------------------------------------------- sharded event-sourced match entity

/**
 * Single-writer sharded match actor.
 * Persists events per turn (`MatchStarted`, `TurnCompleted`, `MatchFinished`) with snapshots every 10 events,
 * while simulating projectile flight in memory at 16 ms ticks and broadcasting `MatchUpdate` snapshots via PubSub.
 */
object MatchEntity:

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("Match")
  val StepMillis: Double = 16.0
  val MaxSoldiersPerTeam: Int = 10
  private val TickInterval = StepMillis.toInt.millis

  def topicName(matchId: String): String = s"match-updates-$matchId"

  sealed trait Command extends CborSerializable
  final case class Start(players: Seq[String], soldiers: Int, replyTo: ActorRef[CommandResult]) extends Command
  final case class Shoot(player: String, expression: String, direction: Direction, replyTo: ActorRef[CommandResult]) extends Command
  final case class GetSnapshot(replyTo: ActorRef[SnapshotReply]) extends Command
  final case class Say(player: String, text: String) extends Command
  private case object Tick extends Command

  final case class CommandResult(refusal: Option[String]) extends CborSerializable
  object CommandResult:
    val Accepted: CommandResult = CommandResult(None)
    def refused(reason: String): CommandResult = CommandResult(Some(reason))

  final case class SnapshotReply(node: String, update: Option[String]) extends CborSerializable

  sealed trait Event extends CborSerializable
  final case class MatchStarted(players: Vector[String], soldiersPerTeam: Int, initialState: MatchCheckpoint) extends Event
  final case class TurnCompleted(shooter: String, expression: String, direction: Direction, nextState: MatchCheckpoint) extends Event
  final case class MatchFinished(shooter: String, expression: String, direction: Direction, winner: String, finalUpdateJson: String) extends Event

  sealed trait State extends CborSerializable
  case object Waiting extends State
  final case class Playing(checkpoint: MatchCheckpoint, turnNumber: Int) extends State
  final case class Finished(winner: String, finalUpdateJson: String, turnsPlayed: Int) extends State

  private final case class InFlight(shooter: String, expression: String, direction: Direction, engine: MatchEngine, published: GameSnapshot)

  val defaultEngine: (Seq[String], Int) => MatchEngine =
    (players, soldiers) => MatchEngine(GameState.init(players, soldiers))

  def apply(matchId: String, node: String): Behavior[Command] =
    Behaviors.setup: context =>
      val topic = context.spawn(Topic[String](topicName(matchId)), "updates")
      withPublisher(matchId, node, json => topic ! Topic.Publish(json))

  def withPublisher(
      matchId: String,
      node: String,
      publish: String => Unit,
      newEngine: (Seq[String], Int) => MatchEngine = defaultEngine
  ): Behavior[Command] =
    Behaviors.setup: context =>
      Behaviors.withTimers: timers =>
        var flight: Option[InFlight] = None

        def publishUpdate(snapshot: GameSnapshot): Unit = publish(Protocol.encode(MatchUpdate(snapshot)))
        def refuse(replyTo: ActorRef[CommandResult], reason: String): Effect[Event, State] =
          Effect.reply(replyTo)(CommandResult.refused(reason))

        EventSourcedBehavior[Command, Event, State](
          persistenceId = PersistenceId(TypeKey.name, matchId),
          emptyState = Waiting,
          commandHandler = (state, command) =>
            command match
              case Say(player, text) =>
                val trimmed = text.trim
                if trimmed.nonEmpty then publish(Protocol.encode(ChatBroadcast(player, trimmed.take(200))))
                Effect.none

              case _ =>
                state match
                  case Waiting =>
                    command match
                      case Start(players, soldiers, replyTo) =>
                        validate(players, soldiers) match
                          case Some(reason) => refuse(replyTo, reason)
                          case None =>
                            val engine = newEngine(players, soldiers)
                            val checkpoint = MatchCheckpoint.from(engine.state)
                            val initial = engine.snapshot
                            Effect
                              .persist(MatchStarted(players.toVector, soldiers, checkpoint))
                              .thenRun((_: State) =>
                                flight = None
                                context.log.info(s"Match $matchId started on $node: ${players.mkString(", ")}")
                                publishUpdate(initial)
                              )
                              .thenReply(replyTo)(_ => CommandResult.Accepted)
                      case Shoot(_, _, _, replyTo) => refuse(replyTo, "the match has not started")
                      case GetSnapshot(replyTo)    => Effect.reply(replyTo)(SnapshotReply(node, None))
                      case Tick                    => timers.cancel(Tick); Effect.none
                      case _: Say                  => Effect.none

                  case Playing(checkpoint, _) =>
                    command match
                      case Start(_, _, replyTo) => refuse(replyTo, "the match has already started")
                      case Shoot(player, expression, direction, replyTo) =>
                        if flight.isDefined then refuse(replyTo, "wait for the projectile to land")
                        else
                          val engine = MatchEngine(checkpoint.toGameState)
                          if player != engine.state.manager.currentPlayer.name then refuse(replyTo, "it is not your turn")
                          else
                            engine.submit(expression, direction) match
                              case Left(ParsingError(msg)) => refuse(replyTo, msg)
                              case Right(submitted) =>
                                flight = Some(InFlight(player, expression, direction, submitted, engine.snapshot))
                                timers.startTimerAtFixedRate(Tick, TickInterval)
                                Effect.reply(replyTo)(CommandResult.Accepted)
                      case GetSnapshot(replyTo) =>
                        val snap = flight.map(_.engine.snapshot).getOrElse(checkpoint.toSnapshot)
                        Effect.reply(replyTo)(SnapshotReply(node, Some(Protocol.encode(MatchUpdate(snap)))))
                      case Tick =>
                        flight match
                          case None => timers.cancel(Tick); Effect.none
                          case Some(active) =>
                            val advanced = active.engine.advance(StepMillis)
                            val snap = advanced.snapshot
                            advanced.winner match
                              case Some(winner) =>
                                val finalJson = Protocol.encode(MatchUpdate(snap))
                                flight = None
                                timers.cancel(Tick)
                                Effect
                                  .persist(MatchFinished(active.shooter, active.expression, active.direction, winner, finalJson))
                                  .thenRun((_: State) =>
                                    if snap != active.published then publish(finalJson)
                                    context.log.info(s"Match $matchId finished on $node: $winner wins")
                                  )
                              case None if advanced.state.projectile.isEmpty && advanced.requestedShot.isEmpty =>
                                val nextCp = MatchCheckpoint.from(advanced.state)
                                flight = None
                                timers.cancel(Tick)
                                Effect
                                  .persist(TurnCompleted(active.shooter, active.expression, active.direction, nextCp))
                                  .thenRun((_: State) => if snap != active.published then publishUpdate(snap))
                              case None =>
                                if snap != active.published then publishUpdate(snap)
                                flight = Some(active.copy(engine = advanced, published = snap))
                                Effect.none
                      case _: Say => Effect.none

                  case Finished(_, finalUpdateJson, _) =>
                    command match
                      case Start(_, _, replyTo)    => refuse(replyTo, "the match is over")
                      case Shoot(_, _, _, replyTo) => refuse(replyTo, "the match is over")
                      case GetSnapshot(replyTo)    => Effect.reply(replyTo)(SnapshotReply(node, Some(finalUpdateJson)))
                      case Tick                    => timers.cancel(Tick); Effect.none
                      case _: Say                  => Effect.none
          ,
          eventHandler = (state, event) =>
            (state, event) match
              case (_, MatchStarted(_, _, initial))                               => Playing(initial, 1)
              case (Playing(_, turn), TurnCompleted(_, _, _, next))               => Playing(next, turn + 1)
              case (_, TurnCompleted(_, _, _, next))                              => Playing(next, 1)
              case (Playing(_, turn), MatchFinished(_, _, _, winner, finalJson))  => Finished(winner, finalJson, turn)
              case (_, MatchFinished(_, _, _, winner, finalJson))                 => Finished(winner, finalJson, 1)
        )
          .withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 10, keepNSnapshots = 2))
          .receiveSignal:
            case (state, RecoveryCompleted) =>
              flight = None
              timers.cancel(Tick)
              state match
                case Playing(_, turn)       => context.log.info(s"Match $matchId recovered on $node at turn $turn")
                case Finished(w, _, turns)  => context.log.info(s"Finished match $matchId ($w won in $turns turns) recovered on $node")
                case Waiting                => ()

  private def validate(players: Seq[String], soldiers: Int): Option[String] =
    if players.size < MapGenerator.MinPlayers || players.size > MapGenerator.MaxPlayers then
      Some(s"a match needs from ${MapGenerator.MinPlayers} to ${MapGenerator.MaxPlayers} players")
    else if players.exists(_.isBlank) || players.distinct.size != players.size then
      Some("the names of the players must not be blank and must be different from each other")
    else if soldiers < 1 || soldiers > MaxSoldiersPerTeam then
      Some(s"every team needs from 1 to $MaxSoldiersPerTeam soldiers")
    else None

// ---------------------------------------------------------------- gateway service facade

trait MatchService:
  def start(matchId: String, players: Seq[String], soldiers: Int): Future[MatchEntity.CommandResult]
  def shoot(matchId: String, player: String, expression: String, direction: Direction): Future[MatchEntity.CommandResult]
  def snapshot(matchId: String): Future[MatchEntity.SnapshotReply]
  def say(matchId: String, player: String, text: String): Unit
  def follow(matchId: String, subscriber: ActorRef[String]): Unit
  def unfollow(matchId: String, subscriber: ActorRef[String]): Unit

class ShardedMatches(system: ActorSystem[?], hub: ActorRef[UpdatesHub.Command], askTimeout: Timeout) extends MatchService:
  private given Timeout = askTimeout
  private val sharding = ClusterSharding(system)
  private def entity(matchId: String) = sharding.entityRefFor(MatchEntity.TypeKey, matchId)

  override def start(matchId: String, players: Seq[String], soldiers: Int): Future[MatchEntity.CommandResult] =
    entity(matchId).ask[MatchEntity.CommandResult](MatchEntity.Start(players, soldiers, _))
  override def shoot(matchId: String, player: String, expression: String, direction: Direction): Future[MatchEntity.CommandResult] =
    entity(matchId).ask[MatchEntity.CommandResult](MatchEntity.Shoot(player, expression, direction, _))
  override def snapshot(matchId: String): Future[MatchEntity.SnapshotReply] =
    entity(matchId).ask[MatchEntity.SnapshotReply](MatchEntity.GetSnapshot(_))
  override def say(matchId: String, player: String, text: String): Unit =
    entity(matchId) ! MatchEntity.Say(player, text)
  override def follow(matchId: String, subscriber: ActorRef[String]): Unit =
    hub ! UpdatesHub.Follow(matchId, subscriber)
  override def unfollow(matchId: String, subscriber: ActorRef[String]): Unit =
    hub ! UpdatesHub.Unfollow(matchId, subscriber)
