package it.unibo.parabellum
package server

import com.typesafe.config.Config
import scala.concurrent.duration.*

/**
 * How the accounts are protected.
 * @param passwordIterations the iterations of the function that hashes the passwords
 * @param tokenSecret        the key that signs the tokens
 * @param tokenLifetime      how long a token is valid
 */
final case class AuthSettings(passwordIterations: Int, tokenSecret: String, tokenLifetime: FiniteDuration)

object AuthSettings:

  /** The secret that comes with the configuration: it is public, so it protects nothing. */
  val DevelopmentSecret: String = "development-only-secret-change-it-before-using-the-server-for-real"

  /** Reads the settings from the `parabellum.auth` part of the configuration. */
  def from(config: Config): AuthSettings =
    val auth = config.getConfig("parabellum.auth")
    AuthSettings(
      passwordIterations = auth.getInt("password-iterations"),
      tokenSecret = auth.getString("token-secret"),
      tokenLifetime = auth.getDuration("token-lifetime").toMillis.millis
    )
