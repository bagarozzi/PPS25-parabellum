package it.unibo.parabellum
package server

import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import scala.util.Try

/**
 * Turns the passwords into something that can be stored: nobody, not even who reads the database,
 * can get the password back. The same password gives a different result every time, because
 * a random salt is part of it.
 *
 * What is stored has the form `iterations:salt:hash`, with salt and hash in base 64.
 * Hashing is slow on purpose, so it must not run on the threads of the actors.
 */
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

  /** Checks a password against what has been stored. What is stored and is not valid never matches. */
  def verify(password: String, stored: String): Boolean =
    stored.split(":") match
      case Array(iterations, salt, expected) =>
        iterations.toIntOption.exists(n => n > 0 && n <= MaxIterations) &&
          Try(MessageDigest.isEqual(derive(password, decode(salt), iterations.toInt), decode(expected))).getOrElse(false)
      case _ => false

  private def derive(password: String, salt: Array[Byte], iterations: Int): Array[Byte] =
    val spec = new PBEKeySpec(password.toCharArray, salt, iterations, HashBits)
    SecretKeyFactory.getInstance(Algorithm).generateSecret(spec).getEncoded

  private def encode(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)

  private def decode(text: String): Array[Byte] = Base64.getDecoder.decode(text)
