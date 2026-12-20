package it.unibo.parabellum
package session

import model.function.Direction
import protocol.{AccountCredentials, ChatBroadcast, DirectMessage, FriendsSnapshot, LoginReply, MatchInvitePayload, MatchUpdate, Protocol, SendChat, SendMessagePayload, ShotRejected, SubmitShot, UserEvent}
import util.MapBorder.given
import view.View
import upickle.default.{read, write}
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket, WebSocketHandshakeException}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{CompletionStage, Executors, ThreadFactory}
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.jdk.FutureConverters.*
import scala.util.{Failure, Try}

/** How a session talks to the server. It is the part that changes between the real thing and the tests. */
private[session] trait Transport:

  /** Sends a message to the server. */
  def send(text: String): Unit

  /** Closes the connection. */
  def close(): Unit

/**
 * A match played on a server: the updates come from the server, and the shots go to the server,
 * as the messages of the protocol. The rules are the ones of the server: this class only shows
 * what it is told and sends what the player does.
 *
 * It does not care how the messages travel, so it can be tried without a network.
 *
 * @param view      the view that follows the match
 * @param transport the connection with the server
 */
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

  /** The server has sent a message. */
  private[session] def receive(text: String): Unit =
    if !closed && !over then
      Protocol.decodeServerMessage(text) match
        case Right(MatchUpdate(snapshot)) =>
          snapshot.winner match
            case Some(winner) =>
              over = true
              view.showEndGame(winner)
            case None => view.render(snapshot)
        case Right(ChatBroadcast(sender, message)) => view.showChatMessage(sender, message)
        case Right(ShotRejected(reason)) => view.showError(reason)
        case Left(error) => view.showError(s"The server sent a message that cannot be read ($error)")

  /** The connection has ended without the player asking for it. */
  private[session] def connectionLost(): Unit =
    if isActive then
      view.showError("The connection with the server has been lost — reconnecting...")
      onUnexpectedDisconnect()

/** The connection with the server, over a WebSocket. */
private[session] class WebSocketTransport extends Transport:

  @volatile private var socket: Option[WebSocket] = None

  // a WebSocket can send a message only when the previous one has been sent: the messages go one after the other
  private val sender =
    val factory: ThreadFactory = runnable =>
      val thread = Thread(runnable, "parabellum-sender")
      thread.setDaemon(true)
      thread
    Executors.newSingleThreadExecutor(factory)

  def attach(webSocket: WebSocket): Unit =
    val previous = socket
    socket = Some(webSocket)
    previous.filter(_ ne webSocket).foreach(old => Try(old.abort()))

  override def send(text: String): Unit =
    Try(sender.execute(() => socket.foreach(webSocket => Try(webSocket.sendText(text, true).join()))))

  override def close(): Unit =
    socket.foreach(webSocket => Try(webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye")))
    sender.shutdown()

/** Hands to a session what the WebSocket receives. A message can come in pieces: they are put together. */
private[session] class SessionListener(session: RemoteSession) extends WebSocket.Listener:

  private val pieces = new java.lang.StringBuilder()

  override def onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
    pieces.append(data)
    if last then
      val text = pieces.toString
      pieces.setLength(0)
      session.receive(text)
    webSocket.request(1)
    null

  override def onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage[?] =
    session.connectionLost()
    null

  override def onError(webSocket: WebSocket, error: Throwable): Unit =
    session.connectionLost()

/** Starts the matches that are played on a server. */
object RemoteSession extends OnlineSessions:

  /** The server has said no, and told why. */
  private final class ServerRefusal(message: String) extends Exception(message)

  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  override def register(server: String, username: String, password: String): Future[Unit] =
    post(server, "/register", credentials(username, password), None)
      .map { response =>
        if response.statusCode() != 201 then
          throw new ServerRefusal(s"The server refused the registration: ${response.body()}")
      }
      .transform(result => unreachable(server)(result))

  /** Proves who the user is, and gets the token that the server wants from now on. */
  override def login(server: String, username: String, password: String): Future[OnlineAccount] =
    post(server, "/login", credentials(username, password), None)
      .map { response =>
        response.statusCode() match
          case 200 => OnlineAccount(server, username, read[LoginReply](response.body()).token)
          case 401 => throw new ServerRefusal("Wrong username or password")
          case _ => throw new ServerRefusal(s"The server refused the login: ${response.body()}")
      }
      .transform(result => unreachable(server)(result))

  override def create(account: OnlineAccount, matchId: String, others: Seq[String], soldiers: Int, view: View): Future[GameSession] =
    val players = OnlineSessions.playersOf(account.username, others)
    startMatch(account, matchId, players, soldiers)
      .flatMap(_ => connect(account, matchId, view))
      .transform(result => unreachable(account.server)(result))

  override def join(account: OnlineAccount, matchId: String, view: View): Future[GameSession] =
    connect(account, matchId, view)
      .transform(result => unreachable(account.server)(result))

  override def friends(account: OnlineAccount): Future[FriendsSnapshot] =
    get(account.server, "/friends", Some(account.token))
      .map { response =>
        response.statusCode() match
          case 200 => read[FriendsSnapshot](response.body())
          case 401 => throw new LoginExpired
          case _ => throw new ServerRefusal(s"Cannot load friends: ${response.body()}")
      }
      .transform(result => unreachable(account.server)(result))

  override def sendFriendRequest(account: OnlineAccount, to: String): Future[Unit] =
    friendPost(account, s"/friends/requests/${encode(to)}")

  override def acceptFriendRequest(account: OnlineAccount, from: String): Future[Unit] =
    friendPost(account, s"/friends/requests/${encode(from)}/accept")

  override def declineFriendRequest(account: OnlineAccount, from: String): Future[Unit] =
    friendPost(account, s"/friends/requests/${encode(from)}/decline")

  override def chatHistory(account: OnlineAccount, friend: String): Future[Seq[DirectMessage]] =
    get(account.server, s"/friends/${encode(friend)}/messages", Some(account.token))
      .map { response =>
        response.statusCode() match
          case 200 => read[Seq[DirectMessage]](response.body())
          case 401 => throw new LoginExpired
          case _ => throw new ServerRefusal(s"Cannot load messages: ${response.body()}")
      }
      .transform(result => unreachable(account.server)(result))

  override def sendDirectMessage(account: OnlineAccount, friend: String, text: String): Future[DirectMessage] =
    post(account.server, s"/friends/${encode(friend)}/messages", write(SendMessagePayload(text)), Some(account.token))
      .map { response =>
        response.statusCode() match
          case 200 => read[DirectMessage](response.body())
          case 401 => throw new LoginExpired
          case _ => throw new ServerRefusal(response.body())
      }
      .transform(result => unreachable(account.server)(result))

  override def inviteToMatch(account: OnlineAccount, friend: String, matchId: String): Future[Unit] =
    post(account.server, s"/friends/${encode(friend)}/invite", write(MatchInvitePayload(matchId)), Some(account.token))
      .map { response =>
        response.statusCode() match
          case 200 => ()
          case 401 => throw new LoginExpired
          case _ => throw new ServerRefusal(response.body())
      }
      .transform(result => unreachable(account.server)(result))

  override def subscribeEvents(account: OnlineAccount, onEvent: UserEvent => Unit): AutoCloseable =
    @volatile var socket: Option[WebSocket] = None
    @volatile var closed = false

    def scheduleReconnect(): Unit =
      if !closed then
        val delayed = java.util.concurrent.CompletableFuture.delayedExecutor(2, java.util.concurrent.TimeUnit.SECONDS)
        delayed.execute(() => connectLoop())

    def connectLoop(): Unit =
      if !closed then
        val listener = new WebSocket.Listener:
          private val pieces = new java.lang.StringBuilder()
          override def onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
            pieces.append(data)
            if last then
              val text = pieces.toString
              pieces.setLength(0)
              if !closed then Try(read[UserEvent](text)).foreach(onEvent)
            webSocket.request(1)
            null
          override def onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage[?] =
            socket = None
            scheduleReconnect()
            null
          override def onError(webSocket: WebSocket, error: Throwable): Unit =
            socket = None
            scheduleReconnect()

        Try(URI.create(s"ws://${account.server}/events?token=${encode(account.token)}")).foreach: uri =>
          http
            .newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .buildAsync(uri, listener)
            .asScala
            .onComplete:
              case scala.util.Success(ws) =>
                if closed then Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye"))
                else socket = Some(ws)
              case scala.util.Failure(_) =>
                scheduleReconnect()

    connectLoop()
    () =>
      closed = true
      socket.foreach(ws => Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye")))

  private def friendPost(account: OnlineAccount, path: String): Future[Unit] =
    post(account.server, path, "", Some(account.token))
      .map { response =>
        response.statusCode() match
          case 200 => ()
          case 401 => throw new LoginExpired
          case _ => throw new ServerRefusal(response.body())
      }
      .transform(result => unreachable(account.server)(result))

  private def credentials(username: String, password: String): String = write(AccountCredentials(username, password))

  private def startMatch(account: OnlineAccount, matchId: String, players: Seq[String], soldiers: Int): Future[Unit] =
    val query = s"players=${encode(players.mkString(","))}&soldiers=$soldiers"
    post(account.server, s"/matches/$matchId?$query", "", Some(account.token)).map { response =>
      response.statusCode() match
        case 200 => ()
        case 401 => throw new LoginExpired
        case _ => throw new ServerRefusal(s"The server refused to start the match: ${response.body()}")
    }

  private def get(server: String, path: String, token: Option[String]): Future[HttpResponse[String]] =
    Future
      .fromTry(Try {
        val builder = HttpRequest
          .newBuilder(URI.create(s"http://$server$path"))
          .timeout(Duration.ofSeconds(10))
          .GET()
        token.foreach(value => builder.header("Authorization", s"Bearer $value"))
        builder.build()
      })
      .flatMap(request => http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).asScala)

  private def post(server: String, path: String, body: String, token: Option[String]): Future[HttpResponse[String]] =
    Future
      .fromTry(Try {
        val builder = HttpRequest
          .newBuilder(URI.create(s"http://$server$path"))
          .timeout(Duration.ofSeconds(10))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
        token.foreach(value => builder.header("Authorization", s"Bearer $value"))
        builder.build()
      })
      .flatMap(request => http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).asScala)

  private def connect(account: OnlineAccount, matchId: String, view: View): Future[GameSession] =
    Future
      .fromTry(Try(URI.create(s"ws://${account.server}/matches/$matchId/play?token=${encode(account.token)}")))
      .flatMap: uri =>
        val transport = new WebSocketTransport
        @volatile var sessionRef: Option[RemoteSession] = None
        @volatile var reconnecting = false

        def scheduleReconnect(): Unit = synchronized {
          if !reconnecting && sessionRef.exists(_.isActive) then
            reconnecting = true
            val delayed = java.util.concurrent.CompletableFuture.delayedExecutor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            delayed.execute: () =>
              sessionRef match
                case Some(activeSession) if activeSession.isActive =>
                  http
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(uri, new SessionListener(activeSession))
                    .asScala
                    .onComplete:
                      case scala.util.Success(ws) =>
                        synchronized { reconnecting = false }
                        if activeSession.isActive then transport.attach(ws)
                        else Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye"))
                      case scala.util.Failure(_) =>
                        synchronized { reconnecting = false }
                        if activeSession.isActive then scheduleReconnect()
                case _ =>
                  synchronized { reconnecting = false }
        }

        val session = new RemoteSession(view, transport, () => scheduleReconnect())
        sessionRef = Some(session)
        http
          .newWebSocketBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .buildAsync(uri, new SessionListener(session))
          .asScala
          .map: webSocket =>
            transport.attach(webSocket)
            session
          .recoverWith:
            case error if handshakeStatus(error).contains(401) => Future.failed(new LoginExpired)

  /** The status with which the server refused to open the WebSocket, if that is what happened. */
  private def handshakeStatus(error: Throwable): Option[Int] =
    Iterator
      .iterate(error)(_.getCause)
      .takeWhile(_ != null)
      .collectFirst { case refused: WebSocketHandshakeException => refused.getResponse.statusCode() }

  /** A failure to reach the server is explained, a refusal of the server already is. */
  private def unreachable[T](server: String)(result: Try[T]): Try[T] = result match
    case Failure(error: ServerRefusal) => Failure(error)
    case Failure(error: LoginExpired) => Failure(error)
    case Failure(error) => Failure(new Exception(s"Cannot reach the server at $server (${describe(error)})", error))
    case success => success

  private def describe(error: Throwable): String =
    Iterator
      .iterate(error)(_.getCause)
      .takeWhile(_ != null)
      .map(_.getMessage)
      .find(message => message != null && message.nonEmpty)
      .getOrElse(error.getClass.getSimpleName)

  private def encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
