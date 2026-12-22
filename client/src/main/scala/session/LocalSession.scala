package it.unibo.parabellum
package session

import controller.{GameState, MatchEngine}
import model.function.{Direction, ParsingError}
import util.MapBorder.given
import view.View
import scalafx.animation.AnimationTimer

/** Local single-machine session driving [[MatchEngine]] on the JavaFX animation loop. */
class LocalSession private (initial: MatchEngine, endsWithWinner: Boolean, view: View) extends GameSession:

  private var engine: MatchEngine = initial
  private var lastTime: Long = System.nanoTime()
  private val timer: AnimationTimer = AnimationTimer(tick)

  override def submit(expression: String, direction: Direction): Unit =
    engine.submit(expression, direction) match
      case Right(updated)              => engine = updated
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

object LocalSession extends SessionFactory:
  override def newMatch(players: Seq[String], soldiers: Int, view: View): GameSession =
    started(new LocalSession(MatchEngine(GameState.init(players, soldiers)), endsWithWinner = true, view))

  override def shootingRange(view: View): GameSession =
    started(new LocalSession(MatchEngine(GameState.initShootingRange()), endsWithWinner = false, view))

  private def started(session: LocalSession): GameSession =
    session.start()
    session
