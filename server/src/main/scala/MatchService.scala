package it.unibo.parabellum
package server

import model.function.Direction
import org.apache.pekko.actor.typed.ActorRef
import scala.concurrent.Future

/**
 * What the gateway needs from the matches: the gateway does not need to know that they are entities of a cluster.
 */
trait MatchService:

  /** Starts a match. */
  def start(matchId: String, players: Seq[String], soldiers: Int): Future[MatchEntity.CommandResult]

  /** A player shoots. The player has to be the authenticated one: see [[MatchEntity.Shoot]]. */
  def shoot(matchId: String, player: String, expression: String, direction: Direction): Future[MatchEntity.CommandResult]

  /** How the match is going at this moment. */
  def snapshot(matchId: String): Future[MatchEntity.SnapshotReply]

  /** A player sends a chat message in the match. */
  def say(matchId: String, player: String, text: String): Unit

  /** From now on, the subscriber receives the JSON of every update of the match. */
  def follow(matchId: String, subscriber: ActorRef[String]): Unit

  /** The subscriber does not receive the updates of the match any more. */
  def unfollow(matchId: String, subscriber: ActorRef[String]): Unit
