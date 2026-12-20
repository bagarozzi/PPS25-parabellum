package it.unibo.parabellum
package server

import model.function.Direction
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.util.Timeout
import scala.concurrent.Future

/**
 * The matches of the cluster: every one is an entity, wherever the cluster has put it.
 *
 * @param system     the actor system of this node
 * @param hub        the followers of the matches that are connected to this node
 * @param askTimeout how long to wait for the answer of a match
 */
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
