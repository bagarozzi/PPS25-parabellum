package it.unibo.parabellum
package server

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.{ActorTestKit, TestProbe}
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.duration.*

class UpdatesHubSpec extends AnyFlatSpec with BeforeAndAfterAll:

  // a plain local actor system: the topics work without a cluster too
  private val testKit =
    ActorTestKit(ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load()))

  override def afterAll(): Unit = testKit.shutdownTestKit()

  private def followersOf(hub: ActorRef[UpdatesHub.Command], matchId: String): Int =
    val probe = testKit.createTestProbe[Int]()
    hub ! UpdatesHub.CountFollowers(matchId, probe.ref)
    probe.receiveMessage()

  // the topic of the hub and the topic of a match find each other through the receptionist,
  // which takes a moment: the update is published again until somebody receives it
  private def publishUntilReceived(topic: ActorRef[Topic.Command[String]], follower: TestProbe[String]): Unit =
    follower.awaitAssert(
      {
        topic ! Topic.Publish("update")
        follower.expectMessage(200.millis, "update")
      },
      10.seconds
    )

  "The hub" should "deliver the updates published by a match to who follows it" in {
    val hub = testKit.spawn(UpdatesHub())
    val follower = testKit.createTestProbe[String]()
    hub ! UpdatesHub.Follow("m1", follower.ref)

    val match1 = testKit.spawn(Topic[String](MatchEntity.topicName("m1")))
    publishUntilReceived(match1, follower)
  }

  it should "not mix up the updates of different matches" in {
    val hub = testKit.spawn(UpdatesHub())
    val followerOfA = testKit.createTestProbe[String]()
    val followerOfB = testKit.createTestProbe[String]()
    hub ! UpdatesHub.Follow("a", followerOfA.ref)
    hub ! UpdatesHub.Follow("b", followerOfB.ref)

    val matchB = testKit.spawn(Topic[String](MatchEntity.topicName("b")))
    publishUntilReceived(matchB, followerOfB)
    followerOfA.expectNoMessage(300.millis)
  }

  it should "count the followers of every match" in {
    val hub = testKit.spawn(UpdatesHub())
    val first = testKit.createTestProbe[String]()
    val second = testKit.createTestProbe[String]()

    assert(followersOf(hub, "m3") == 0)

    hub ! UpdatesHub.Follow("m3", first.ref)
    hub ! UpdatesHub.Follow("m3", second.ref)
    assert(followersOf(hub, "m3") == 2)

    // following twice is the same as following once
    hub ! UpdatesHub.Follow("m3", second.ref)
    assert(followersOf(hub, "m3") == 2)

    hub ! UpdatesHub.Unfollow("m3", first.ref)
    assert(followersOf(hub, "m3") == 1)

    hub ! UpdatesHub.Unfollow("m3", second.ref)
    assert(followersOf(hub, "m3") == 0)
  }

  it should "forget a match when the last follower leaves, and follow it again later" in {
    val hub = testKit.spawn(UpdatesHub())
    val follower = testKit.createTestProbe[String]()

    hub ! UpdatesHub.Follow("m4", follower.ref)
    hub ! UpdatesHub.Unfollow("m4", follower.ref)
    assert(followersOf(hub, "m4") == 0)

    hub ! UpdatesHub.Follow("m4", follower.ref)
    assert(followersOf(hub, "m4") == 1)

    val match4 = testKit.spawn(Topic[String](MatchEntity.topicName("m4")))
    publishUntilReceived(match4, follower)
  }

  it should "ignore who leaves a match that nobody follows" in {
    val hub = testKit.spawn(UpdatesHub())
    val stranger = testKit.createTestProbe[String]()
    hub ! UpdatesHub.Unfollow("nobody-follows-this", stranger.ref)
    assert(followersOf(hub, "nobody-follows-this") == 0)
  }
