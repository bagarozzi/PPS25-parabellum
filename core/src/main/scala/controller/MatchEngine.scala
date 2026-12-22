package it.unibo.parabellum
package controller

import model.function.{Direction, FunctionParser, ParsingError, Shot}
import snapshot.GameSnapshot
import util.BoundingBox

/** Pure match engine shared between the local ScalaFX loop and the server-authoritative MatchEntity. */
case class MatchEngine(state: GameState, requestedShot: Option[Shot] = None):

  def submit(expression: String, direction: Direction): Either[ParsingError, MatchEngine] =
    FunctionParser.parse(expression).map(fn => copy(requestedShot = Some(Shot(fn, direction))))

  def advance(dt: Double)(using border: BoundingBox): MatchEngine =
    copy(state = GameState.update(state, dt, requestedShot), requestedShot = None)

  def snapshot: GameSnapshot = GameSnapshot.from(state)

  def winner: Option[String] = state.winner.map(_.name)
