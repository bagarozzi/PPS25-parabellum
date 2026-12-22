package it.unibo.parabellum
package server

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.duration.*

class AuthSpec extends AnyFlatSpec:

  private val Iterations = 1000
  private val Secret = "a-secret-that-is-only-used-by-the-tests-0123456789"

  "PasswordHasher" should "salt, hash, and verify passwords while rejecting malformed hashes" in {
    val h1 = PasswordHasher.hash("a good password", Iterations)
    val h2 = PasswordHasher.hash("a good password", Iterations)
    assert(h1 != h2)
    assert(!h1.contains("a good password"))
    assert(PasswordHasher.verify("a good password", h1))
    assert(!PasswordHasher.verify("wrong password", h1))
    assert(PasswordHasher.verify("a good password", PasswordHasher.hash("a good password", 2000)))
    assert(Seq("", "plain", "x:y:z", "-5:AAAA:AAAA", "999999999:AAAA:AAAA", "1000:not b64:not b64")
      .forall(bad => !PasswordHasher.verify("a good password", bad)))
  }

  "Tokens" should "issue and verify signed JWTs and reject expired, forged, or cross-secret tokens" in {
    val tokens = new Tokens(Secret, 1.hour)
    val issued = tokens.issue("anna")
    assert(tokens.verify(issued) == Some("anna"))
    assert(new Tokens(Secret, 1.hour).verify(issued) == Some("anna"))
    assert(new Tokens(Secret, -1.minute).verify(new Tokens(Secret, -1.minute).issue("anna")).isEmpty)
    assert(new Tokens("other-secret-0123456789-0123456789", 1.hour).verify(issued).isEmpty)

    val Array(header, _, sig) = issued.split('.')
    val forged = Base64.getUrlEncoder.withoutPadding.encodeToString("""{"sub":"luca"}""".getBytes(StandardCharsets.UTF_8))
    assert(tokens.verify(s"$header.$forged.$sig").isEmpty)
    assert(Seq("", "abc", "a.b.c", "....").forall(tokens.verify(_).isEmpty))
  }
