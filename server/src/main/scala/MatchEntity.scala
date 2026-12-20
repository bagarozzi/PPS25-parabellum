package it.unibo.parabellum
package server

import controller.{GameState, MatchEngine}
import model.function.{Direction, ParsingError}
import protocol.{ChatBroadcast, MatchUpdate, Protocol}
import snapshot.GameSnapshot
import util.MapGenerator
import util.MapBorder.given
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.EntityTypeKey
import org.apache.pekko.persistence.typed.{PersistenceId, RecoveryCompleted}
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EventSourcedBehavior, RetentionCriteria}
import scala.concurrent.duration.*

/**
 * A match, as an event-sourced entity of the cluster: the cluster decides on which node it lives
 * and keeps at most one active instance of it (single-writer authority).
 *
 * The entity owns the [[MatchEngine]] and enforces the rules that the engine does not know about,
 * because they are about who is allowed to do what:
 *  - a match is started once, with its players;
 *  - a shot is accepted only from the player whose turn it is, when no projectile is on its way,
 *    and only if it is a valid function; otherwise it is refused, with the reason, and nothing changes.
 *
 * State persistence is performed **per-turn** via event sourcing (`MatchStarted`, `TurnCompleted`,
 * `MatchFinished`), with periodic state snapshots every 10 events. While a projectile is in flight,
 * a fixed-step 16 ms timer advances the physics in memory and broadcasts [[MatchUpdate]] snapshots
 * on the match [[Topic]]. If the hosting node crashes, Cluster Sharding recovers the entity on a
 * surviving node from the latest persisted turn without hammering the database on every physics tick.
 */
object MatchEntity:

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("Match")

  /** The game time, in milliseconds, that every tick of the timer makes pass. */
  val StepMillis: Double = 16.0

  /** The most soldiers that a team can have: they have to find room on the map. */
  val MaxSoldiersPerTeam: Int = 10

  private val TickInterval = StepMillis.toInt.millis

  /** The name of the topic where the updates of a match are published. */
  def topicName(matchId: String): String = s"match-updates-$matchId"

  sealed trait Command extends CborSerializable

  /**
   * Starts the match.
   * @param players  the names of the players, in turn order
   * @param soldiers the number of soldiers of each team
   */
  final case class Start(players: Seq[String], soldiers: Int, replyTo: ActorRef[CommandResult]) extends Command

  /**
   * A player shoots.
   * @param player     the player who shoots: whoever receives the request from a client must fill it
   *                   with the authenticated player, never with what the client says
   * @param expression the mathematical function followed by the projectile
   * @param direction  the direction of travel of the projectile
   */
  final case class Shoot(player: String, expression: String, direction: Direction, replyTo: ActorRef[CommandResult]) extends Command

  /** Asks how the match is going at this moment, for who starts to follow it while it is being played. */
  final case class GetSnapshot(replyTo: ActorRef[SnapshotReply]) extends Command

  /** A player sends a message in the match chat. */
  final case class Say(player: String, text: String) extends Command

  private case object Tick extends Command

  /** The answer to a command: it has been accepted (no refusal) or refused, with the reason. */
  final case class CommandResult(refusal: Option[String]) extends CborSerializable

  object CommandResult:
    val Accepted: CommandResult = CommandResult(None)
    def refused(reason: String): CommandResult = CommandResult(Some(reason))

  /**
   * @param node   the address of the node where the match lives
   * @param update the JSON of the [[MatchUpdate]] that describes the match, or nothing if it has not started yet
   */
  final case class SnapshotReply(node: String, update: Option[String]) extends CborSerializable

  /** Domain events persisted to the journal at match start and at the end of every turn. */
  sealed trait Event extends CborSerializable

  final case class MatchStarted(
      players: Vector[String],
      soldiersPerTeam: Int,
      initialState: MatchCheckpoint
  ) extends Event

  final case class TurnCompleted(
      shooter: String,
      expression: String,
      direction: Direction,
      nextState: MatchCheckpoint
  ) extends Event

  final case class MatchFinished(
      shooter: String,
      expression: String,
      direction: Direction,
      winner: String,
      finalUpdateJson: String
  ) extends Event

  /** Persistent state of a match across turns. */
  sealed trait State extends CborSerializable

  case object Waiting extends State
  final case class Playing(checkpoint: MatchCheckpoint, turnNumber: Int) extends State
  final case class Finished(winner: String, finalUpdateJson: String, turnsPlayed: Int) extends State

  /** Transient in-flight projectile simulation for the active turn (not persisted on every 16 ms tick). */
  private final case class InFlight(
      shooter: String,
      expression: String,
      direction: Direction,
      engine: MatchEngine,
      published: GameSnapshot
  )

  /** The entity of a match, that publishes its updates on the topic of the match. */
  def apply(matchId: String, node: String): Behavior[Command] =
    Behaviors.setup: context =>
      val topic = context.spawn(Topic[String](topicName(matchId)), "updates")
      withPublisher(matchId, node, json => topic ! Topic.Publish(json))

  /** The default way to create the engine of a match: a random map, with the soldiers of the players on it. */
  val defaultEngine: (Seq[String], Int) => MatchEngine =
    (players, soldiers) => MatchEngine(GameState.init(players, soldiers))

  /**
   * The event-sourced entity of a match.
   * @param matchId   the identifier of the match, that is also the persistence identifier of the entity
   * @param node      the address of the node that hosts the entity
   * @param publish   how an update is delivered to who follows the match
   * @param newEngine how the engine is created when the match starts (tests use a fixed map)
   */
  def withPublisher(
      matchId: String,
      node: String,
      publish: String => Unit,
      newEngine: (Seq[String], Int) => MatchEngine = defaultEngine
  ): Behavior[Command] =
    Behaviors.setup: context =>
      Behaviors.withTimers: timers =>
        var flight: Option[InFlight] = None

        def publishUpdate(snapshot: GameSnapshot): Unit =
          publish(Protocol.encode(MatchUpdate(snapshot)))

        def publishChat(player: String, text: String): Unit =
          val trimmed = text.trim
          if trimmed.nonEmpty then publish(Protocol.encode(ChatBroadcast(player, trimmed.take(200))))

        def refuse(replyTo: ActorRef[CommandResult], reason: String): Effect[Event, State] =
          Effect.reply(replyTo)(CommandResult.refused(reason))

        EventSourcedBehavior[Command, Event, State](
          persistenceId = PersistenceId(TypeKey.name, matchId),
          emptyState = Waiting,
          commandHandler = (state, command) =>
            state match
              case Waiting =>
                command match
                  case Start(players, soldiers, replyTo) =>
                    validate(players, soldiers) match
                      case Some(reason) => refuse(replyTo, reason)
                      case None =>
                        val engine = newEngine(players, soldiers)
                        val checkpoint = MatchCheckpoint.from(engine.state)
                        val initialSnapshot = engine.snapshot
                        Effect
                          .persist(MatchStarted(players.toVector, soldiers, checkpoint))
                          .thenRun((_: State) =>
                            flight = None
                            context.log.info(s"Match $matchId started on $node: ${players.mkString(", ")}")
                            publishUpdate(initialSnapshot)
                          )
                          .thenReply(replyTo)(_ => CommandResult.Accepted)
                  case Shoot(_, _, _, replyTo) =>
                    refuse(replyTo, "the match has not started")
                  case GetSnapshot(replyTo) =>
                    Effect.reply(replyTo)(SnapshotReply(node, None))
                  case Say(player, text) =>
                    publishChat(player, text)
                    Effect.none
                  case Tick =>
                    timers.cancel(Tick)
                    Effect.none

              case Playing(checkpoint, _) =>
                command match
                  case Start(_, _, replyTo) =>
                    refuse(replyTo, "the match has already started")
                  case Shoot(player, expression, direction, replyTo) =>
                    if flight.isDefined then refuse(replyTo, "wait for the projectile to land")
                    else
                      val engine = MatchEngine(checkpoint.toGameState)
                      if player != engine.state.manager.currentPlayer.name then refuse(replyTo, "it is not your turn")
                      else
                        engine.submit(expression, direction) match
                          case Left(ParsingError(message)) => refuse(replyTo, message)
                          case Right(submitted) =>
                            flight = Some(InFlight(player, expression, direction, submitted, engine.snapshot))
                            timers.startTimerAtFixedRate(Tick, TickInterval)
                            Effect.reply(replyTo)(CommandResult.Accepted)
                  case GetSnapshot(replyTo) =>
                    val currentSnapshot = flight.map(_.engine.snapshot).getOrElse(checkpoint.toSnapshot)
                    Effect.reply(replyTo)(SnapshotReply(node, Some(Protocol.encode(MatchUpdate(currentSnapshot)))))
                  case Say(player, text) =>
                    publishChat(player, text)
                    Effect.none
                  case Tick =>
                    flight match
                      case None =>
                        timers.cancel(Tick)
                        Effect.none
                      case Some(active) =>
                        val advanced = active.engine.advance(StepMillis)
                        val snapshot = advanced.snapshot
                        advanced.winner match
                          case Some(winner) =>
                            val finalJson = Protocol.encode(MatchUpdate(snapshot))
                            flight = None
                            timers.cancel(Tick)
                            Effect
                              .persist(MatchFinished(active.shooter, active.expression, active.direction, winner, finalJson))
                              .thenRun((_: State) =>
                                if snapshot != active.published then publish(finalJson)
                                context.log.info(s"Match $matchId is over on $node: $winner wins")
                              )
                          case None if advanced.state.projectile.isEmpty && advanced.requestedShot.isEmpty =>
                            val nextCheckpoint = MatchCheckpoint.from(advanced.state)
                            flight = None
                            timers.cancel(Tick)
                            Effect
                              .persist(TurnCompleted(active.shooter, active.expression, active.direction, nextCheckpoint))
                              .thenRun((_: State) =>
                                if snapshot != active.published then publishUpdate(snapshot)
                              )
                          case None =>
                            if snapshot != active.published then publishUpdate(snapshot)
                            flight = Some(active.copy(engine = advanced, published = snapshot))
                            Effect.none

              case Finished(_, finalUpdateJson, _) =>
                command match
                  case Start(_, _, replyTo) =>
                    refuse(replyTo, "the match is over")
                  case Shoot(_, _, _, replyTo) =>
                    refuse(replyTo, "the match is over")
                  case GetSnapshot(replyTo) =>
                    Effect.reply(replyTo)(SnapshotReply(node, Some(finalUpdateJson)))
                  case Say(player, text) =>
                    publishChat(player, text)
                    Effect.none
                  case Tick =>
                    timers.cancel(Tick)
                    Effect.none
          ,
          eventHandler = (state, event) =>
            (state, event) match
              case (_, MatchStarted(_, _, initialState)) =>
                Playing(initialState, turnNumber = 1)
              case (Playing(_, turnNumber), TurnCompleted(_, _, _, nextState)) =>
                Playing(nextState, turnNumber + 1)
              case (_, TurnCompleted(_, _, _, nextState)) =>
                Playing(nextState, turnNumber = 1)
              case (Playing(_, turnNumber), MatchFinished(_, _, _, winner, finalUpdateJson)) =>
                Finished(winner, finalUpdateJson, turnsPlayed = turnNumber)
              case (_, MatchFinished(_, _, _, winner, finalUpdateJson)) =>
                Finished(winner, finalUpdateJson, turnsPlayed = 1)
        )
          .withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 10, keepNSnapshots = 2))
          .receiveSignal:
            case (Playing(checkpoint, turnNumber), RecoveryCompleted) =>
              flight = None
              timers.cancel(Tick)
              context.log.info(s"Match $matchId recovered on $node at turn $turnNumber")
            case (Finished(winner, _, turnsPlayed), RecoveryCompleted) =>
              flight = None
              timers.cancel(Tick)
              context.log.info(s"Finished match $matchId ($winner won in $turnsPlayed turns) recovered on $node")
            case (Waiting, RecoveryCompleted) =>
              flight = None
              timers.cancel(Tick)

  private def validate(players: Seq[String], soldiers: Int): Option[String] =
    if players.size < MapGenerator.MinPlayers || players.size > MapGenerator.MaxPlayers then
      Some(s"a match needs from ${MapGenerator.MinPlayers} to ${MapGenerator.MaxPlayers} players")
    else if players.exists(_.isBlank) || players.distinct.size != players.size then
      Some("the names of the players must not be blank and must be different from each other")
    else if soldiers < 1 || soldiers > MaxSoldiersPerTeam then
      Some(s"every team needs from 1 to $MaxSoldiersPerTeam soldiers")
    else None
