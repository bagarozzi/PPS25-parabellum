package it.unibo.parabellum
package session

import org.scalatest.flatspec.AnyFlatSpec

class OnlineSessionsSpec extends AnyFlatSpec:

  "The players of an online match" should "start with the user that creates it" in {
    assert(OnlineSessions.playersOf("anna", Seq("luca", "marco")) == Seq("anna", "luca", "marco"))
  }

  they should "contain every player only once, even if the user writes himself" in {
    assert(OnlineSessions.playersOf("anna", Seq("luca", "Anna", " LUCA ")) == Seq("anna", "luca"))
  }

  they should "ignore the empty names" in {
    assert(OnlineSessions.playersOf("anna", Seq("", " ", "luca")) == Seq("anna", "luca"))
  }
