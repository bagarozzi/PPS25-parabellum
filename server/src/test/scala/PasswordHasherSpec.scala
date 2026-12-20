package it.unibo.parabellum
package server

import org.scalatest.flatspec.AnyFlatSpec

class PasswordHasherSpec extends AnyFlatSpec:

  // few iterations: the tests do not need to be hard to break
  private val Iterations = 1000

  "A hashed password" should "be recognized when the password is right" in {
    val stored = PasswordHasher.hash("a good password", Iterations)
    assert(PasswordHasher.verify("a good password", stored))
  }

  it should "not be recognized when the password is wrong" in {
    val stored = PasswordHasher.hash("a good password", Iterations)
    assert(!PasswordHasher.verify("a good passwore", stored))
    assert(!PasswordHasher.verify("", stored))
  }

  it should "not reveal the password" in {
    assert(!PasswordHasher.hash("a good password", Iterations).contains("a good password"))
  }

  it should "be different every time, even for the same password" in {
    assert(PasswordHasher.hash("a good password", Iterations) != PasswordHasher.hash("a good password", Iterations))
  }

  it should "still be recognized when it has been hashed with another number of iterations" in {
    val stored = PasswordHasher.hash("a good password", 2000)
    assert(PasswordHasher.verify("a good password", stored))
  }

  "What is stored" should "never match when it is not a hashed password" in {
    assert(!PasswordHasher.verify("a good password", ""))
    assert(!PasswordHasher.verify("a good password", "a good password"))
    assert(!PasswordHasher.verify("a good password", "x:y:z"))
    assert(!PasswordHasher.verify("a good password", "-5:AAAA:AAAA"))
    assert(!PasswordHasher.verify("a good password", "999999999:AAAA:AAAA"))
    assert(!PasswordHasher.verify("a good password", "1000:not base 64:not base 64 either"))
  }
