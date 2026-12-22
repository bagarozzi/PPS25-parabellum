package it.unibo.parabellum
package session

import model.function.Direction
import protocol.{AccountCredentials, ChatBroadcast, DirectMessage, FriendsSnapshot, LoginReply, MatchInvitePayload, MatchUpdate, Protocol, SendChat, SendMessagePayload, ShotRejected, SubmitShot, UserEvent}
import util.MapBorder.given
import view.View
import upickle.default.{Reader, read, write}
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket, WebSocketHandshakeException}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{CompletableFuture, CompletionStage, Executors, ThreadFactory, TimeUnit}
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.jdk.FutureConverters.*
import scala.util.{Failure, Success, Try}

private[session] trait Transport:
  def send(text: String): Unit
  def close(): Unit

/** Online match session receiving full `GameSnapshot` broadcasts and forwarding player actions over WebSocket. */
class RemoteSession private[session] (
    view: View,
    transport: Transport,
    onUnexpectedDisconnect: () => Unit = () => ()
) extends GameSession:

  @volatile private var closed = false
  @volatile private var over = false

  private[session] def isActive: Boolean = !closed && !over

  override def submit(expression: String, direction: Direction): Unit =
    if !closed then transport.send(Protocol.encode(SubmitShot(expression, direction)))

  override def sendChat(text: String): Unit =
    val trimmed = text.trim
    if !closed && trimmed.nonEmpty then transport.send(Protocol.encode(SendChat(trimmed)))

  override def close(): Unit = synchronized {
    if !closed then
      closed = true
      transport.close()
  }

  private[session] def receive(text: String): Unit =
    if isActive then
      Protocol.decodeServerMessage(text) match
        case Right(MatchUpdate(snapshot)) =>
          snapshot.winner match
            case Some(winner) =>
              over = true
              view.showEndGame(winner)
            case None => view.render(snapshot)
        case Right(ChatBroadcast(sender, message)) => view.showChatMessage(sender, message)
        case Right(ShotRejected(reason))           => view.showError(reason)
        case Left(error)                           => view.showError(s"The server sent a message that cannot be read ($error)")

  private[session] def connectionLost(): Unit =
    if isActive then
      view.showError("The connection with the server has been lost — reconnecting...")
      onUnexpectedDisconnect()

private[session] class WebSocketTransport extends Transport:
  @volatile private var socket: Option[WebSocket] = None
  private val sender =
    val factory: ThreadFactory = r => { val t = Thread(r, "parabellum-sender"); t.setDaemon(true); t }
    Executors.newSingleThreadExecutor(factory)

  def attach(ws: WebSocket): Unit =
    val prev = socket
    socket = Some(ws)
    prev.filter(_ ne ws).foreach(old => Try(old.abort()))

  override def send(text: String): Unit =
    Try(sender.execute(() => socket.foreach(ws => Try(ws.sendText(text, true).join()))))

  override def close(): Unit =
    socket.foreach(ws => Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye")))
    sender.shutdown()

private[session] class TextFrameListener(onMessage: String => Unit, onDisconnect: () => Unit) extends WebSocket.Listener:
  private val buf = new java.lang.StringBuilder()

  override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
    buf.append(data)
    if last then
      val text = buf.toString
      buf.setLength(0)
      onMessage(text)
    ws.request(1)
    null

  override def onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage[?] =
    onDisconnect()
    null

  override def onError(ws: WebSocket, error: Throwable): Unit = onDisconnect()

/** HTTP + WebSocket client implementing [[OnlineSessions]] with automatic reconnection. */
object RemoteSession extends OnlineSessions:

  private final class ServerRefusal(message: String) extends Exception(message)
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  override def register(server: String, username: String, password: String): Future[Unit] =
    call(server, "POST", "/register", Some(write(AccountCredentials(username, password))), None) { res =>
      if res.statusCode() != 201 then throw new ServerRefusal(s"The server refused the registration: ${res.body()}")
    }

  override def login(server: String, username: String, password: String): Future[OnlineAccount] =
    call(server, "POST", "/login", Some(write(AccountCredentials(username, password))), None) { res =>
      res.statusCode() match
        case 200 => OnlineAccount(server, username, read[LoginReply](res.body()).token)
        case 401 => throw new ServerRefusal("Wrong username or password")
        case _   => throw new ServerRefusal(s"The server refused the login: ${res.body()}")
    }

  override def create(account: OnlineAccount, matchId: String, others: Seq[String], soldiers: Int, view: View): Future[GameSession] =
    val query = s"players=${encode(OnlineSessions.playersOf(account.username, others).mkString(","))}&soldiers=$soldiers"
    authedUnit(account, "POST", s"/matches/$matchId?$query", Some(""), "The server refused to start the match: ")
      .flatMap(_ => connectMatch(account, matchId, view))
      .transform(unreachable(account.server))

  override def join(account: OnlineAccount, matchId: String, view: View): Future[GameSession] =
    connectMatch(account, matchId, view).transform(unreachable(account.server))

  override def friends(account: OnlineAccount): Future[FriendsSnapshot] =
    authedJson[FriendsSnapshot](account, "GET", "/friends", None, "Cannot load friends: ")

  override def sendFriendRequest(account: OnlineAccount, to: String): Future[Unit] =
    authedUnit(account, "POST", s"/friends/requests/${encode(to)}", Some(""))

  override def acceptFriendRequest(account: OnlineAccount, from: String): Future[Unit] =
    authedUnit(account, "POST", s"/friends/requests/${encode(from)}/accept", Some(""))

  override def declineFriendRequest(account: OnlineAccount, from: String): Future[Unit] =
    authedUnit(account, "POST", s"/friends/requests/${encode(from)}/decline", Some(""))

  override def chatHistory(account: OnlineAccount, friend: String): Future[Seq[DirectMessage]] =
    authedJson[Seq[DirectMessage]](account, "GET", s"/friends/${encode(friend)}/messages", None, "Cannot load messages: ")

  override def sendDirectMessage(account: OnlineAccount, friend: String, text: String): Future[DirectMessage] =
    authedJson[DirectMessage](account, "POST", s"/friends/${encode(friend)}/messages", Some(write(SendMessagePayload(text))))

  override def inviteToMatch(account: OnlineAccount, friend: String, matchId: String): Future[Unit] =
    authedUnit(account, "POST", s"/friends/${encode(friend)}/invite", Some(write(MatchInvitePayload(matchId))))

  override def subscribeEvents(account: OnlineAccount, onEvent: UserEvent => Unit): AutoCloseable =
    @volatile var socket: Option[WebSocket] = None
    @volatile var closed = false

    def reconnect(): Unit =
      if !closed then
        CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS).execute(() => open())

    def open(): Unit =
      if !closed then
        val listener = new TextFrameListener(
          text => if !closed then Try(read[UserEvent](text)).foreach(onEvent),
          () => { socket = None; reconnect() }
        )
        Try(URI.create(s"ws://${account.server}/events?token=${encode(account.token)}")).foreach: uri =>
          http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, listener).asScala.onComplete:
            case Success(ws) => if closed then Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye")) else socket = Some(ws)
            case Failure(_)  => reconnect()

    open()
    () =>
      closed = true
      socket.foreach(ws => Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye")))

  private def connectMatch(account: OnlineAccount, matchId: String, view: View): Future[GameSession] =
    Future
      .fromTry(Try(URI.create(s"ws://${account.server}/matches/$matchId/play?token=${encode(account.token)}")))
      .flatMap: uri =>
        val transport = new WebSocketTransport
        @volatile var sessionRef: Option[RemoteSession] = None
        @volatile var reconnecting = false

        def listenerFor(s: RemoteSession) = new TextFrameListener(s.receive, () => s.connectionLost())

        def scheduleReconnect(): Unit = synchronized {
          if !reconnecting && sessionRef.exists(_.isActive) then
            reconnecting = true
            CompletableFuture.delayedExecutor(1500, TimeUnit.MILLISECONDS).execute: () =>
              sessionRef match
                case Some(active) if active.isActive =>
                  http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, listenerFor(active)).asScala.onComplete:
                    case Success(ws) =>
                      synchronized { reconnecting = false }
                      if active.isActive then transport.attach(ws) else Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye"))
                    case Failure(_) =>
                      synchronized { reconnecting = false }
                      if active.isActive then scheduleReconnect()
                case _ => synchronized { reconnecting = false }
        }

        val session = new RemoteSession(view, transport, () => scheduleReconnect())
        sessionRef = Some(session)
        http
          .newWebSocketBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .buildAsync(uri, listenerFor(session))
          .asScala
          .map { ws => transport.attach(ws); session }
          .recoverWith { case err if handshakeStatus(err).contains(401) => Future.failed(new LoginExpired) }

  private def authedUnit(account: OnlineAccount, method: String, path: String, body: Option[String], errPrefix: String = ""): Future[Unit] =
    call(account.server, method, path, body, Some(account.token)) { res =>
      res.statusCode() match
        case 200 => ()
        case 401 => throw new LoginExpired
        case _   => throw new ServerRefusal(s"$errPrefix${res.body()}")
    }

  private def authedJson[A: Reader](account: OnlineAccount, method: String, path: String, body: Option[String], errPrefix: String = ""): Future[A] =
    call(account.server, method, path, body, Some(account.token)) { res =>
      res.statusCode() match
        case 200 => read[A](res.body())
        case 401 => throw new LoginExpired
        case _   => throw new ServerRefusal(s"$errPrefix${res.body()}")
    }

  private def call[A](server: String, method: String, path: String, body: Option[String], token: Option[String])(
      handle: HttpResponse[String] => A
  ): Future[A] =
    Future
      .fromTry(Try {
        val b = HttpRequest.newBuilder(URI.create(s"http://$server$path")).timeout(Duration.ofSeconds(10))
        token.foreach(t => b.header("Authorization", s"Bearer $t"))
        body match
          case Some(json) => b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json))
          case None       => b.GET()
        b.build()
      })
      .flatMap(req => http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).asScala)
      .map(handle)
      .transform(unreachable(server))

  private def handshakeStatus(error: Throwable): Option[Int] =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).collectFirst { case e: WebSocketHandshakeException => e.getResponse.statusCode() }

  private def unreachable[T](server: String)(result: Try[T]): Try[T] = result match
    case Failure(e: ServerRefusal) => Failure(e)
    case Failure(e: LoginExpired)  => Failure(e)
    case Failure(e) =>
      val msg = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).map(_.getMessage).find(m => m != null && m.nonEmpty).getOrElse(e.getClass.getSimpleName)
      Failure(new Exception(s"Cannot reach the server at $server ($msg)", e))
    case ok => ok

  private def encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
