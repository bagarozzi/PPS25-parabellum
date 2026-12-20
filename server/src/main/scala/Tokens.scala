package it.unibo.parabellum
package server

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.time.Instant
import java.util.Date
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * The tokens that prove who a person is: after a login the person shows the token, and does not need
 * the password any more. A token says who it is for, and until when; it is signed, so nobody can
 * change it. Every node of the cluster that has the same secret can check the tokens of the others.
 *
 * @param secret   the key that signs the tokens
 * @param lifetime how long a token is valid
 */
class Tokens(secret: String, lifetime: FiniteDuration):

  private val algorithm = Algorithm.HMAC256(secret)
  private val verifier = JWT.require(algorithm).build()

  /** A token for the user. */
  def issue(username: String): String =
    val now = Instant.now()
    JWT
      .create()
      .withSubject(username)
      .withIssuedAt(Date.from(now))
      .withExpiresAt(Date.from(now.plusMillis(lifetime.toMillis)))
      .sign(algorithm)

  /** The user that the token is for, if the token is genuine and has not expired. */
  def verify(token: String): Option[String] =
    Try(verifier.verify(token)).toOption.flatMap(decoded => Option(decoded.getSubject))
