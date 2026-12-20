package it.unibo.parabellum
package protocol

import org.scalatest.flatspec.AnyFlatSpec

class MatchIdsSpec extends AnyFlatSpec:

  "A match name" should "be made of letters, digits, - and _" in {
    assert(Seq("match-1", "Match_2", "a", "A-b_9", "x" * 64).forall(MatchIds.isValid))
  }

  it should "not be empty or too long" in {
    assert(!MatchIds.isValid(""))
    assert(!MatchIds.isValid("x" * 65))
  }

  it should "not contain anything that would be a problem in an address" in {
    assert(Seq("a b", "a/b", "a.b", "a?b", "a&b", "a%20b", "\u00e9", " ", "a\n").forall(name => !MatchIds.isValid(name)))
  }
