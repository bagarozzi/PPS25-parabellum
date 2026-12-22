package it.unibo.parabellum
package protocol

import model.function.Direction
import snapshot.GameSnapshot
import upickle.default.{ReadWriter, read, write}
import scala.util.Try

// ---------------------------------------------------------------- match WebSocket protocol

/** Messages sent from client to server over `/matches/{id}/play`. */
sealed trait ClientMessage derives ReadWriter
case class SubmitShot(expression: String, direction: Direction) extends ClientMessage derives ReadWriter
case class SendChat(text: String) extends ClientMessage derives ReadWriter

/** Messages sent from server to client over `/matches/{id}/play`. */
sealed trait ServerMessage derives ReadWriter
case class MatchUpdate(snapshot: GameSnapshot) extends ServerMessage derives ReadWriter
case class ChatBroadcast(sender: String, text: String) extends ServerMessage derives ReadWriter
case class ShotRejected(reason: String) extends ServerMessage derives ReadWriter

object Protocol:
  def encode(message: ClientMessage): String = write(message)
  def encode(message: ServerMessage): String = write(message)
  def decodeClientMessage(json: String): Either[String, ClientMessage] = decode[ClientMessage](json)
  def decodeServerMessage(json: String): Either[String, ServerMessage] = decode[ServerMessage](json)

  private def decode[T: ReadWriter](json: String): Either[String, T] =
    Try(read[T](json)).toEither.left.map(error => s"Invalid message: ${error.getMessage}")

// ---------------------------------------------------------------- accounts & social payloads

case class AccountCredentials(username: String, password: String) derives ReadWriter
case class LoginReply(token: String) derives ReadWriter
case class FriendsSnapshot(friends: Seq[String], incoming: Seq[String], outgoing: Seq[String]) derives ReadWriter
object FriendsSnapshot:
  val Empty: FriendsSnapshot = FriendsSnapshot(Seq.empty, Seq.empty, Seq.empty)

case class DirectMessage(from: String, to: String, text: String, timestamp: Long) derives ReadWriter
case class SendMessagePayload(text: String) derives ReadWriter
case class MatchInvitePayload(matchId: String) derives ReadWriter

/** Real-time notifications pushed over `/events`. */
sealed trait UserEvent derives ReadWriter
case class FriendsChanged() extends UserEvent derives ReadWriter
case class DirectMessageEvent(message: DirectMessage) extends UserEvent derives ReadWriter
case class MatchInviteEvent(from: String, matchId: String) extends UserEvent derives ReadWriter

// ---------------------------------------------------------------- cluster & match status

case class ClusterStatusSnapshot(
    selfAddress: String,
    selfStatus: String,
    leader: Option[String],
    upMembers: Seq[String],
    unreachable: Seq[String]
) derives ReadWriter

case class MatchStatusSnapshot(
    matchId: String,
    hostNode: String,
    started: Boolean,
    snapshot: Option[GameSnapshot]
) derives ReadWriter

// ---------------------------------------------------------------- shared validation rules

object AccountRules:
  val UsernameRule: String = "a username has from 3 to 32 lowercase letters, digits, - or _"
  val PasswordRule: String = "a password has from 8 to 128 characters"

  def normalize(username: String): String = username.trim.toLowerCase
  def isValidUsername(username: String): Boolean = username.matches("[a-z0-9_-]{3,32}")
  def isValidPassword(password: String): Boolean = password.length >= 8 && password.length <= 128

object MatchIds:
  val Rule: String = "a match name has from 1 to 64 letters, digits, - or _"
  def isValid(matchId: String): Boolean = matchId.matches("[A-Za-z0-9_-]{1,64}")
