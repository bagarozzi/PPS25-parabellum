package it.unibo.parabellum
package session

import controller.{GameState, MatchEngine}
import model.function.{Direction, ParsingError}
import util.MapBorder.given
import view.View
import scalafx.animation.AnimationTimer

/**
 * A match played on this machine: the game loop of the client makes the match advance and tells the view what happens.
 * The rules live in the [[MatchEngine]]: this class only connects it to the clock and to the view.
 * It has to be used from the JavaFX thread, the one of the game loop and of the user interface.
 *
 * @param initial        the engine of the match
 * @param endsWithWinner whether the session ends when a winner is found (the shooting range never ends by itself)
 * @param view           the view that follows the match
 */
class LocalSession private (initial: MatchEngine, endsWithWinner: Boolean, view: View) extends GameSession:

  private var engine: MatchEngine = initial
  private var lastTime: Long = System.nanoTime()
  private val timer: AnimationTimer = AnimationTimer(tick)

  override def submit(expression: String, direction: Direction): Unit =
    engine.submit(expression, direction) match
      case Right(updated) => engine = updated
      case Left(ParsingError(message)) => view.showError(message)

  override def close(): Unit = timer.stop()

  private def start(): Unit =
    lastTime = System.nanoTime()
    timer.start()

  private def tick(time: Long): Unit =
    engine = engine.advance((time - lastTime) / 1_000_000)
    lastTime = time
    engine.winner match
      case Some(winner) if endsWithWinner =>
        timer.stop()
        view.showEndGame(winner)
      case _ =>
        view.render(engine.snapshot)

/** Starts matches that are played on this machine. */
object LocalSession extends SessionFactory:

  override def newMatch(players: Seq[String], soldiers: Int, view: View): GameSession =
    started(new LocalSession(MatchEngine(GameState.init(players, soldiers)), endsWithWinner = true, view))

  override def shootingRange(view: View): GameSession =
    started(new LocalSession(MatchEngine(GameState.initShootingRange()), endsWithWinner = false, view))

  private def started(session: LocalSession): GameSession =
    session.start()
    session
