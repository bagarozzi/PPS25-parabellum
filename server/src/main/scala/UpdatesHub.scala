package it.unibo.parabellum
package server

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors

/** Per-node Distributed PubSub hub: keeps one shared `Topic` actor per active key (match or user). */
object UpdatesHub:

  sealed trait Command
  final case class Follow(key: String, subscriber: ActorRef[String]) extends Command
  final case class Unfollow(key: String, subscriber: ActorRef[String]) extends Command
  final case class CountFollowers(key: String, replyTo: ActorRef[Int]) extends Command

  private final case class Followed(topic: ActorRef[Topic.Command[String]], subscribers: Set[ActorRef[String]])

  def apply(topicName: String => String = MatchEntity.topicName): Behavior[Command] =
    Behaviors.setup: context =>
      def loop(followed: Map[String, Followed], nextId: Int): Behavior[Command] =
        Behaviors.receiveMessage:
          case Follow(key, subscriber) =>
            followed.get(key) match
              case Some(cur) =>
                cur.topic ! Topic.Subscribe(subscriber)
                loop(followed.updated(key, cur.copy(subscribers = cur.subscribers + subscriber)), nextId)
              case None =>
                val topic = context.spawn(Topic[String](topicName(key)), s"topic-$nextId")
                topic ! Topic.Subscribe(subscriber)
                loop(followed.updated(key, Followed(topic, Set(subscriber))), nextId + 1)

          case Unfollow(key, subscriber) =>
            followed.get(key) match
              case None => Behaviors.same
              case Some(cur) =>
                cur.topic ! Topic.Unsubscribe(subscriber)
                val remaining = cur.subscribers - subscriber
                if remaining.isEmpty then
                  context.stop(cur.topic)
                  loop(followed - key, nextId)
                else loop(followed.updated(key, cur.copy(subscribers = remaining)), nextId)

          case CountFollowers(key, replyTo) =>
            replyTo ! followed.get(key).fold(0)(_.subscribers.size)
            Behaviors.same

      loop(Map.empty, 0)
