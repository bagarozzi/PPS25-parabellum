package it.unibo.parabellum
package util

import org.scalatest.flatspec.AnyFlatSpec

class PositionSpec extends AnyFlatSpec:

  "Position.map" should "apply the function to each coordinate on its own" in {
    assert(Position(2, 3).map(_ * 10) == Position(20, 30))
  }

  "Position" should "translate by some quantities or by another position" in {
    assert(Position(1, 2).traslate(3, 4) == Position(4, 6))
    assert(Position(1, 2).traslate(Position(3, 4)) == Position(4, 6))
  }
