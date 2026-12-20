package it.unibo.parabellum
package protocol

import upickle.default.ReadWriter

/** The credentials that a person sends to register or to log in. */
case class AccountCredentials(username: String, password: String) derives ReadWriter

/** The answer to a login: the token to show, from then on, to prove who the person is. */
case class LoginReply(token: String) derives ReadWriter

/**
 * The social state of an account: who is already a friend, who has sent a request,
 * and to whom this user has sent a request that is still waiting for an answer.
 */
case class FriendsSnapshot(friends: Seq[String], incoming: Seq[String], outgoing: Seq[String]) derives ReadWriter

object FriendsSnapshot:
  val Empty: FriendsSnapshot = FriendsSnapshot(Seq.empty, Seq.empty, Seq.empty)

/** A private direct message exchanged between friends. */
case class DirectMessage(from: String, to: String, text: String, timestamp: Long) derives ReadWriter

/** The payload to send a direct message. */
case class SendMessagePayload(text: String) derives ReadWriter

/** The payload to invite a friend to a match. */
case class MatchInvitePayload(matchId: String) derives ReadWriter

/** Real-time notifications pushed by the server to a logged-in user over `/events`. */
sealed trait UserEvent derives ReadWriter

/** The user's friends list or pending requests changed (client should refresh `/friends`). */
case class FriendsChanged() extends UserEvent derives ReadWriter

/** A friend sent a direct message to this user. */
case class DirectMessageEvent(message: DirectMessage) extends UserEvent derives ReadWriter

/** A friend invited this user to join an online match. */
case class MatchInviteEvent(from: String, matchId: String) extends UserEvent derives ReadWriter

/**
 * The rules that usernames and passwords follow. They are shared by the clients and the server:
 * a client can tell the user what is wrong without asking the server, and the server does not trust the client.
 */
object AccountRules:

  /** The rule for the usernames, ready to be shown to the user. */
  val UsernameRule: String = "a username has from 3 to 32 lowercase letters, digits, - or _"

  /** The rule for the passwords, ready to be shown to the user. */
  val PasswordRule: String = "a password has from 8 to 128 characters"

  /** The username in the form that is stored: usernames do not depend on upper and lower case. */
  def normalize(username: String): String = username.trim.toLowerCase

  def isValidUsername(username: String): Boolean = username.matches("[a-z0-9_-]{3,32}")

  def isValidPassword(password: String): Boolean = password.length >= 8 && password.length <= 128
