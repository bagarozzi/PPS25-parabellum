package it.unibo.parabellum
package server

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors

/**
 * The followers of the matches that are connected to this node.
 *
 * The updates of a match are published on a topic, that is shared by all the nodes of the cluster.
 * Every node needs only one topic actor for each match that has followers: this actor keeps them,
 * creates the topic of a match when the first follower arrives and stops it when the last one leaves.
 */
object UpdatesHub:

  sealed trait Command

  /** The subscriber starts to receive the updates of the match. */
  final case class Follow(matchId: String, subscriber: ActorRef[String]) extends Command

  /** The subscriber does not receive the updates of the match any more. */
  final case class Unfollow(matchId: String, subscriber: ActorRef[String]) extends Command

  /** Asks how many followers a match has on this node. */
  final case class CountFollowers(matchId: String, replyTo: ActorRef[Int]) extends Command

  private final case class Followed(topic: ActorRef[Topic.Command[String]], subscribers: Set[ActorRef[String]])

  def apply(topicName: String => String = MatchEntity.topicName): Behavior[Command] =
    Behaviors.setup: context =>

      // `topics` only counts the topics created so far: it gives each of them a name that is never used twice
      def hub(followed: Map[String, Followed], topics: Int): Behavior[Command] =
        Behaviors.receiveMessage:
          case Follow(matchId, subscriber) =>
            followed.get(matchId) match
              case Some(current) =>
                current.topic ! Topic.Subscribe(subscriber)
                hub(followed.updated(matchId, current.copy(subscribers = current.subscribers + subscriber)), topics)
              case None =>
                val topic = context.spawn(Topic[String](topicName(matchId)), s"topic-$topics")
                topic ! Topic.Subscribe(subscriber)
                hub(followed.updated(matchId, Followed(topic, Set(subscriber))), topics + 1)

          case Unfollow(matchId, subscriber) =>
            followed.get(matchId) match
              case None => Behaviors.same
              case Some(current) =>
                current.topic ! Topic.Unsubscribe(subscriber)
                val remaining = current.subscribers - subscriber
                if remaining.isEmpty then
                  context.stop(current.topic)
                  hub(followed - matchId, topics)
                else hub(followed.updated(matchId, current.copy(subscribers = remaining)), topics)

          case CountFollowers(matchId, replyTo) =>
            replyTo ! followed.get(matchId).fold(0)(_.subscribers.size)
            Behaviors.same

      hub(Map.empty, 0)
