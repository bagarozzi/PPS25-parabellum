package it.unibo.parabellum
package server

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.persistence.testkit.scaladsl.EventSourcedBehaviorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec

class UserEntitySpec extends AnyFlatSpec with BeforeAndAfterAll:

  // the journal is in memory, and a local actor system is enough: no database and no cluster are needed.
  // The test kit also checks that commands, events and state can be serialized, as they will be in the cluster and in the journal.
  private val testKit =
    ActorTestKit(
      EventSourcedBehaviorTestKit.config.withFallback(
        ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
      )
    )

  override def afterAll(): Unit = testKit.shutdownTestKit()

  private def user(username: String) =
    EventSourcedBehaviorTestKit[UserEntity.Command, UserEntity.Event, UserEntity.Account](testKit.system, UserEntity(username))

  "A UserEntity" should "register a new account" in {
    val account = user("anna")
    val result = account.runCommand[UserEntity.RegisterResult](UserEntity.Register("hash-of-anna", _))
    assert(result.reply == UserEntity.RegisterResult(true))
    assert(result.event == UserEntity.Registered("hash-of-anna"))
    assert(result.state == UserEntity.Account(Some("hash-of-anna")))
  }

  it should "refuse to register an account that exists, and keep the first password" in {
    val account = user("luca")
    account.runCommand[UserEntity.RegisterResult](UserEntity.Register("first-hash", _))

    val second = account.runCommand[UserEntity.RegisterResult](UserEntity.Register("second-hash", _))
    assert(second.reply == UserEntity.RegisterResult(false))
    assert(second.hasNoEvents)

    val hash = account.runCommand[UserEntity.PasswordHashReply](UserEntity.GetPasswordHash(_))
    assert(hash.reply == UserEntity.PasswordHashReply(Some("first-hash")))
  }

  it should "know nothing about an account that was never registered" in {
    val account = user("marco")
    val hash = account.runCommand[UserEntity.PasswordHashReply](UserEntity.GetPasswordHash(_))
    assert(hash.reply == UserEntity.PasswordHashReply(None))
    assert(hash.hasNoEvents)
  }

  it should "remember the account when it is started again from the journal" in {
    val account = user("sara")
    account.runCommand[UserEntity.RegisterResult](UserEntity.Register("hash-of-sara", _))

    val restarted = account.restart()
    assert(restarted.state == UserEntity.Account(Some("hash-of-sara")))

    val taken = account.runCommand[UserEntity.RegisterResult](UserEntity.Register("another-hash", _))
    assert(taken.reply == UserEntity.RegisterResult(false))
  }

  it should "manage friend requests, acceptances, declines, and remember them after a restart" in {
    val anna = user("anna-friends")
    anna.runCommand[UserEntity.RegisterResult](UserEntity.Register("hash", _))

    // cannot add self
    val selfReq = anna.runCommand[UserEntity.FriendActionResult](UserEntity.SendFriendRequest("anna-friends", _))
    assert(selfReq.reply.refusal.isDefined)
    assert(selfReq.hasNoEvents)

    // send outgoing request to luca
    val sent = anna.runCommand[UserEntity.FriendActionResult](UserEntity.SendFriendRequest("luca", _))
    assert(sent.reply == UserEntity.FriendActionResult.Accepted)
    assert(sent.event == UserEntity.FriendRequestSent("luca"))

    // duplicate outgoing request is refused
    val dup = anna.runCommand[UserEntity.FriendActionResult](UserEntity.SendFriendRequest("luca", _))
    assert(dup.reply.refusal.isDefined)
    assert(dup.hasNoEvents)

    // receive incoming request from marco and accept it
    val received = anna.runCommand[UserEntity.FriendActionResult](UserEntity.ReceiveFriendRequest("marco", _))
    assert(received.reply == UserEntity.FriendActionResult.Accepted)
    val accepted = anna.runCommand[UserEntity.FriendActionResult](UserEntity.AcceptFriendRequest("marco", _))
    assert(accepted.reply == UserEntity.FriendActionResult.BecameFriends)
    assert(accepted.event == UserEntity.FriendAdded("marco"))

    // receive incoming request from sara and decline it
    anna.runCommand[UserEntity.FriendActionResult](UserEntity.ReceiveFriendRequest("sara", _))
    val declined = anna.runCommand[UserEntity.FriendActionResult](UserEntity.DeclineFriendRequest("sara", _))
    assert(declined.reply == UserEntity.FriendActionResult.Accepted)
    assert(declined.event == UserEntity.FriendRequestRemoved("sara"))

    // mutual request: luca sends a request while anna already has an outgoing request to luca -> becomes friends
    val mutual = anna.runCommand[UserEntity.FriendActionResult](UserEntity.ReceiveFriendRequest("luca", _))
    assert(mutual.reply == UserEntity.FriendActionResult.BecameFriends)
    assert(mutual.event == UserEntity.FriendAdded("luca"))

    // restart and verify persistence
    anna.restart()
    val state = anna.runCommand[UserEntity.FriendsReply](UserEntity.GetFriends(_))
    assert(state.reply == UserEntity.FriendsReply(friends = Seq("luca", "marco"), incoming = Seq.empty, outgoing = Seq.empty))
  }
