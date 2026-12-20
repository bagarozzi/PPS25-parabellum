package it.unibo.parabellum
package protocol

import model.function.Direction
import snapshot.GameSnapshot
import upickle.default.{ReadWriter, read, write}
import scala.util.Try

/*
 * The messages exchanged between a client and the server. They are plain data and are written as JSON,
 * so they can travel over a WebSocket and between the nodes of the cluster, and a person can read them.
 * Every message carries a "$type" field with its name, for example:
 *   {"$type":"SubmitShot","expression":"sin(x)","direction":"Positive"}
 */

/** What a client can say to the server. */
sealed trait ClientMessage derives ReadWriter

/**
 * The player whose turn it is shoots.
 * @param expression the mathematical function followed by the projectile, as typed by the player
 * @param direction  the direction of travel of the projectile
 */
case class SubmitShot(expression: String, direction: Direction) extends ClientMessage derives ReadWriter

/**
 * A player sends a message in the in-game match chat.
 * @param text the message content
 */
case class SendChat(text: String) extends ClientMessage derives ReadWriter

/** What the server can say to a client. */
sealed trait ServerMessage derives ReadWriter

/**
 * The match has changed: this is how it looks now.
 * @param snapshot everything the client needs to draw the match
 */
case class MatchUpdate(snapshot: GameSnapshot) extends ServerMessage derives ReadWriter

/**
 * A chat message sent by a player in the match.
 * @param sender the player who sent the message
 * @param text   the message text
 */
case class ChatBroadcast(sender: String, text: String) extends ServerMessage derives ReadWriter

/**
 * A shot has not been accepted, and the match goes on as if it had never been submitted.
 * @param reason why, ready to be shown to the player
 */
case class ShotRejected(reason: String) extends ServerMessage derives ReadWriter

/** Turns the messages into JSON and back. */
object Protocol:

  def encode(message: ClientMessage): String = write(message)

  def encode(message: ServerMessage): String = write(message)

  /** Reads a message sent by a client: text that is not a valid message gives an error, it never throws. */
  def decodeClientMessage(json: String): Either[String, ClientMessage] = decode[ClientMessage](json)

  /** Reads a message sent by the server: text that is not a valid message gives an error, it never throws. */
  def decodeServerMessage(json: String): Either[String, ServerMessage] = decode[ServerMessage](json)

  private def decode[T: ReadWriter](json: String): Either[String, T] =
    Try(read[T](json)).toEither.left.map(error => s"Invalid message: ${error.getMessage}")
