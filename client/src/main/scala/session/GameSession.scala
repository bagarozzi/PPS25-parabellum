package it.unibo.parabellum
package session

import model.function.Direction
import view.View

/**
 * A match that a player is following on this client, wherever it is actually played
 * (on this machine or on a server).
 * The session tells what happens to the [[View]] it was created with.
 */
trait GameSession:

  /**
   * Submits the shot of the current player.
   * An invalid expression is not an error of the session: it is reported to the view and the match goes on.
   *
   * @param expression the mathematical function followed by the projectile, as typed by the player
   * @param direction  the direction of travel of the projectile
   */
  def submit(expression: String, direction: Direction): Unit

  /** Sends a chat message to the other players in the match, if supported by the session. */
  def sendChat(text: String): Unit = ()

  /** Leaves the match: the session stops talking to the view. */
  def close(): Unit

/**
 * Starts the sessions. The user interface asks it for a session and does not need to know
 * where the match is played.
 */
trait SessionFactory:

  /**
   * Starts a match.
   * @param players  the names of the players, in turn order
   * @param soldiers the number of soldiers of each team
   * @param view     the view that follows the match
   */
  def newMatch(players: Seq[String], soldiers: Int, view: View): GameSession

  /**
   * Starts a shooting range, where a single soldier can practice without enemies.
   * @param view the view that follows the session
   */
  def shootingRange(view: View): GameSession
