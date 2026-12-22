package it.unibo.parabellum
package session

import controller.GameState
import model.function.Direction
import protocol.{ChatBroadcast, MatchUpdate, Protocol, SendChat, ShotRejected, SubmitShot}
import snapshot.GameSnapshot
import util.BoundingBox
import util.MapBorder.given
import view.View
import org.scalatest.flatspec.AnyFlatSpec

class RemoteSessionSpec extends AnyFlatSpec:

  /** A view that remembers what it has been told. */
  private class RecordingView extends View:
    var rendered = Vector.empty[GameSnapshot]
    var winners = Vector.empty[String]
    var errors = Vector.empty[String]
    var chats = Vector.empty[(String, String)]

    override def render(snapshot: GameSnapshot)(using border: BoundingBox): Unit = rendered :+= snapshot
    override def showEndGame(winner: String): Unit = winners :+= winner
    override def showError(message: String): Unit = errors :+= message
    override def showChatMessage(sender: String, text: String): Unit = chats :+= (sender, text)
    override def start(): Unit = ()

  /** A connection that remembers what it has been asked to send. */
  private class RecordingTransport extends Transport:
    var sent = Vector.empty[String]
    var closings = 0

    override def send(text: String): Unit = sent :+= text
    override def close(): Unit = closings += 1

  private class Fixture:
    val view = new RecordingView
    val transport = new RecordingTransport
    val session = new RemoteSession(view, transport)

  private val snapshot = GameSnapshot.from(GameState.init(Seq("a", "b"), 1))

  private def update(snapshot: GameSnapshot): String = Protocol.encode(MatchUpdate(snapshot))

  "A RemoteSession" should "show every update that the server sends" in {
    val f = new Fixture
    f.session.receive(update(snapshot))
    assert(f.view.rendered == Vector(snapshot))
    assert(f.view.winners.isEmpty && f.view.errors.isEmpty)
  }

  it should "announce the winner and then ignore what comes next" in {
    val f = new Fixture
    f.session.receive(update(snapshot.copy(winner = Some("a"))))
    f.session.receive(update(snapshot))
    assert(f.view.winners == Vector("a"))
    assert(f.view.rendered.isEmpty)
  }

  it should "tell the player why a shot has been rejected" in {
    val f = new Fixture
    f.session.receive(Protocol.encode(ShotRejected("it is not your turn")))
    assert(f.view.errors == Vector("it is not your turn"))
    assert(f.view.rendered.isEmpty)
  }

  it should "tell the player that the server has sent something that cannot be read" in {
    val f = new Fixture
    f.session.receive("this is not json")
    assert(f.view.errors.size == 1)
    assert(f.view.errors.head.contains("cannot be read"))
  }

  it should "send the shots to the server, as the messages of the protocol" in {
    val f = new Fixture
    f.session.submit("sin(x) * 2", Direction.Negative)
    assert(f.transport.sent.map(Protocol.decodeClientMessage) == Vector(Right(SubmitShot("sin(x) * 2", Direction.Negative))))
  }

  it should "tell the player that the connection has been lost" in {
    val f = new Fixture
    f.session.connectionLost()
    assert(f.view.errors.size == 1)
    assert(f.view.errors.head.contains("connection"))
  }

  it should "not complain about a connection that the player has closed" in {
    val f = new Fixture
    f.session.close()
    f.session.connectionLost()
    assert(f.view.errors.isEmpty)
  }

  it should "stop listening and talking once it is closed, and close the connection only once" in {
    val f = new Fixture
    f.session.close()
    f.session.close()
    f.session.receive(update(snapshot))
    f.session.submit("0", Direction.Positive)
    assert(f.transport.closings == 1)
    assert(f.view.rendered.isEmpty)
    assert(f.transport.sent.isEmpty)
  }

  it should "not say that the connection is lost when the match is over" in {
    val f = new Fixture
    f.session.receive(update(snapshot.copy(winner = Some("a"))))
    f.session.connectionLost()
    assert(f.view.errors.isEmpty)
  }

  it should "send and display in-game chat messages" in {
    val f = new Fixture
    f.session.sendChat("  hello! ")
    assert(f.transport.sent.map(Protocol.decodeClientMessage) == Vector(Right(SendChat("hello!"))))
    f.session.receive(Protocol.encode(ChatBroadcast("luca", "nice shot")))
    assert(f.view.chats == Vector(("luca", "nice shot")))
  }

  it should "trigger automatic reconnection only when disconnected during an active match" in {
    var reconnectAttempts = 0
    val view = new RecordingView
    val transport = new RecordingTransport
    val session = new RemoteSession(view, transport, () => reconnectAttempts += 1)

    session.connectionLost()
    assert(reconnectAttempts == 1)

    // once the match ends, disconnects do not schedule reconnection
    session.receive(update(snapshot.copy(winner = Some("a"))))
    session.connectionLost()
    assert(reconnectAttempts == 1)

    // nor after an explicit close()
    val session2 = new RemoteSession(view, transport, () => reconnectAttempts += 1)
    session2.close()
    session2.connectionLost()
    assert(reconnectAttempts == 1)
  }

  "OnlineSessions.playersOf" should "put the creator first, normalize, deduplicate, and skip blanks" in {
    assert(OnlineSessions.playersOf("anna", Seq("luca", "marco")) == Seq("anna", "luca", "marco"))
    assert(OnlineSessions.playersOf("anna", Seq("luca", "Anna", " LUCA ", "", " ")) == Seq("anna", "luca"))
  }
