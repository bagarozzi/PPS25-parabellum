package it.unibo.parabellum
package protocol

import upickle.default.{read, write}
import org.scalatest.flatspec.AnyFlatSpec

class AccountsSpec extends AnyFlatSpec:

  "A username" should "have from 3 to 32 lowercase letters, digits, - or _" in {
    assert(Seq("anna", "luca_99", "a-b", "x" * 32, "abc").forall(AccountRules.isValidUsername))
  }

  it should "not be too short or too long" in {
    assert(!AccountRules.isValidUsername("ab"))
    assert(!AccountRules.isValidUsername("x" * 33))
  }

  it should "not contain anything that would be a problem in an address or in the name of an entity" in {
    assert(Seq("Anna", "a b", "a|b", "a/b", "a.b", "a?b", "anna!", "").forall(name => !AccountRules.isValidUsername(name)))
  }

  it should "be stored without spaces around it and in lowercase" in {
    assert(AccountRules.normalize("  Anna ") == "anna")
    assert(AccountRules.isValidUsername(AccountRules.normalize("  Anna ")))
  }

  "A password" should "have from 8 to 128 characters" in {
    assert(AccountRules.isValidPassword("12345678"))
    assert(AccountRules.isValidPassword("x" * 128))
    assert(!AccountRules.isValidPassword("1234567"))
    assert(!AccountRules.isValidPassword("x" * 129))
  }

  "The messages of the accounts" should "be written and read as JSON" in {
    val credentials = AccountCredentials("anna", "a good password")
    assert(read[AccountCredentials](write(credentials)) == credentials)
    assert(read[LoginReply](write(LoginReply("a.token.here"))) == LoginReply("a.token.here"))
    val friends = FriendsSnapshot(Seq("luca"), Seq("marco"), Seq("sara"))
    assert(read[FriendsSnapshot](write(friends)) == friends)
    val dm = DirectMessage("anna", "luca", "ciao", 123456L)
    assert(read[DirectMessage](write(dm)) == dm)
    val payload = SendMessagePayload("hello")
    assert(read[SendMessagePayload](write(payload)) == payload)
    val ev1: UserEvent = FriendsChanged()
    val ev2: UserEvent = DirectMessageEvent(dm)
    val ev3: UserEvent = MatchInviteEvent("anna", "duel-1")
    assert(read[UserEvent](write(ev1)) == ev1)
    assert(read[UserEvent](write(ev2)) == ev2)
    assert(read[UserEvent](write(ev3)) == ev3)
    assert(read[MatchInvitePayload](write(MatchInvitePayload("duel-1"))) == MatchInvitePayload("duel-1"))
  }
