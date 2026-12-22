package it.unibo.parabellum
package server

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.typesafe.config.Config
import java.security.{MessageDigest, SecureRandom}
import java.time.Instant
import java.util.{Base64, Date}
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import scala.concurrent.duration.*
import scala.util.Try

final case class AuthSettings(passwordIterations: Int, tokenSecret: String, tokenLifetime: FiniteDuration)

object AuthSettings:
  val DevelopmentSecret: String = "development-only-secret-change-it-before-using-the-server-for-real"

  def from(config: Config): AuthSettings =
    val auth = config.getConfig("parabellum.auth")
    AuthSettings(
      passwordIterations = auth.getInt("password-iterations"),
      tokenSecret = auth.getString("token-secret"),
      tokenLifetime = auth.getDuration("token-lifetime").toMillis.millis
    )

/** Salted PBKDF2-HMAC-SHA256 password hashing stored as `iterations:salt:hash` (base64). */
object PasswordHasher:
  private val Algorithm = "PBKDF2WithHmacSHA256"
  private val HashBits = 256
  private val SaltBytes = 16
  private val MaxIterations = 5_000_000
  private val random = new SecureRandom()

  def hash(password: String, iterations: Int): String =
    val salt = new Array[Byte](SaltBytes)
    random.nextBytes(salt)
    s"$iterations:${encode(salt)}:${encode(derive(password, salt, iterations))}"

  def verify(password: String, stored: String): Boolean =
    stored.split(":") match
      case Array(iterations, salt, expected) =>
        iterations.toIntOption.exists(n => n > 0 && n <= MaxIterations) &&
          Try(MessageDigest.isEqual(derive(password, decode(salt), iterations.toInt), decode(expected))).getOrElse(false)
      case _ => false

  private def derive(password: String, salt: Array[Byte], iterations: Int): Array[Byte] =
    SecretKeyFactory.getInstance(Algorithm).generateSecret(new PBEKeySpec(password.toCharArray, salt, iterations, HashBits)).getEncoded

  private def encode(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)
  private def decode(text: String): Array[Byte] = Base64.getDecoder.decode(text)

/** HMAC-SHA256 JWT tokens shared across all cluster nodes via `TOKEN_SECRET`. */
class Tokens(secret: String, lifetime: FiniteDuration):
  private val algorithm = Algorithm.HMAC256(secret)
  private val verifier = JWT.require(algorithm).build()

  def issue(username: String): String =
    val now = Instant.now()
    JWT
      .create()
      .withSubject(username)
      .withIssuedAt(Date.from(now))
      .withExpiresAt(Date.from(now.plusMillis(lifetime.toMillis)))
      .sign(algorithm)

  def verify(token: String): Option[String] =
    Try(verifier.verify(token)).toOption.flatMap(decoded => Option(decoded.getSubject))
