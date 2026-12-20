package it.unibo.parabellum
package server

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.duration.*

class TokensSpec extends AnyFlatSpec:

  private val secret = "a-secret-that-is-only-used-by-the-tests-0123456789"

  "A token" should "say who it was issued to" in {
    val tokens = new Tokens(secret, 1.hour)
    assert(tokens.verify(tokens.issue("anna")) == Some("anna"))
  }

  it should "be checked by whoever has the same secret" in {
    val issued = new Tokens(secret, 1.hour).issue("anna")
    assert(new Tokens(secret, 1.hour).verify(issued) == Some("anna"))
  }

  it should "not be accepted when it has expired" in {
    val tokens = new Tokens(secret, -1.minute)
    assert(tokens.verify(tokens.issue("anna")).isEmpty)
  }

  it should "not be accepted when it was signed with another secret" in {
    val issued = new Tokens("another-secret-that-is-only-used-by-the-tests-9876543210", 1.hour).issue("anna")
    assert(new Tokens(secret, 1.hour).verify(issued).isEmpty)
  }

  it should "not be accepted when somebody has changed who it is for" in {
    val tokens = new Tokens(secret, 1.hour)
    val Array(header, _, signature) = tokens.issue("anna").split('.')
    val forgedPayload = Base64.getUrlEncoder.withoutPadding.encodeToString("""{"sub":"luca"}""".getBytes(StandardCharsets.UTF_8))
    assert(tokens.verify(s"$header.$forgedPayload.$signature").isEmpty)
  }

  it should "not be accepted when it is not a token at all" in {
    val tokens = new Tokens(secret, 1.hour)
    assert(Seq("", "abc", "a.b.c", "....").forall(text => tokens.verify(text).isEmpty))
  }
