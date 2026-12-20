package it.unibo.parabellum
package controller

import model.function.{Direction, FunctionParser, ParsingError, Shot}
import snapshot.GameSnapshot
import util.BoundingBox

/**
 * The engine of a single match: it takes the shots chosen by the players, makes the time pass
 * and describes what is going on.
 * It is a plain value, with no clock and no user interface, so the same engine can be driven by the
 * game loop of a client (match played on the same machine) or by a server (hosted match).
 *
 * @param state         the state of the match
 * @param requestedShot the shot chosen by a player, waiting for the next advance of the match
 */
case class MatchEngine(state: GameState, requestedShot: Option[Shot] = None):

  /**
   * Submits the shot of a player. It will be fired as soon as the match advances.
   * @param expression the mathematical function followed by the projectile, as typed by the player
   * @param direction  the direction of travel of the projectile
   * @return the engine with the shot waiting, or the error if the expression is not a valid function
   */
  def submit(expression: String, direction: Direction): Either[ParsingError, MatchEngine] =
    FunctionParser.parse(expression).map(function => copy(requestedShot = Some(Shot(function, direction))))

  /**
   * Makes the time pass.
   * @param dt     the time passed since the last advance, in milliseconds
   * @param border the bounding box of the map
   * @return the engine at the new instant: the waiting shot, if any, has been handed to the match
   */
  def advance(dt: Double)(using border: BoundingBox): MatchEngine =
    copy(state = GameState.update(state, dt, requestedShot), requestedShot = None)

  /** A description of the match that a client can draw. */
  def snapshot: GameSnapshot = GameSnapshot.from(state)

  /** The name of the winner, if the match is over. */
  def winner: Option[String] = state.winner.map(_.name)
