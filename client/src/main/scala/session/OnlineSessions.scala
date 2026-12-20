package it.unibo.parabellum
package session

import protocol.{AccountRules, DirectMessage, FriendsSnapshot, UserEvent}
import view.View
import scala.concurrent.Future

/**
 * Who is logged in on a server: what the client remembers after a login, so that the user does not
 * have to write his password again. The token proves who he is, until it expires.
 *
 * @param server   the address of the server, for example `127.0.0.1:8080`
 * @param username the user that is logged in
 * @param token    the token that the server gave at the login
 */
case class OnlineAccount(server: String, username: String, token: String)

/** The login is not valid any more (for example the token has expired): the user has to log in again. */
class LoginExpired extends Exception("Your login has expired: log in again")

/**
 * Starts the sessions that are played on a server. Connecting takes time and can fail, so the results
 * are not returned at once: the user interface waits for them and tells the user why something failed.
 * Whoever plays has an account on the server: he logs in once, and then plays as that account.
 */
trait OnlineSessions:

  /**
   * Creates an account on the server.
   * @param server   the address of the server, for example `127.0.0.1:8080`
   * @param username the username (see [[protocol.AccountRules]])
   * @param password the password
   */
  def register(server: String, username: String, password: String): Future[Unit]

  /**
   * Logs in on the server.
   * @param server   the address of the server
   * @param username the username
   * @param password the password
   * @return the account that is logged in, to use for the matches
   */
  def login(server: String, username: String, password: String): Future[OnlineAccount]

  /**
   * Starts a match on the server and plays it. The user that is logged in always takes part in it,
   * and plays first.
   * @param account  the user that is logged in
   * @param matchId  the name of the match, that has to follow [[protocol.MatchIds]]
   * @param others   the usernames of the other players, in turn order
   * @param soldiers the number of soldiers of each team
   * @param view     the view that follows the match
   */
  def create(account: OnlineAccount, matchId: String, others: Seq[String], soldiers: Int, view: View): Future[GameSession]

  /**
   * Plays a match that is already on the server.
   * @param account the user that is logged in
   * @param matchId the name of the match
   * @param view    the view that follows the match
   */
  def join(account: OnlineAccount, matchId: String, view: View): Future[GameSession]

  /** Loads the user's friends and pending friend requests from the server. */
  def friends(account: OnlineAccount): Future[FriendsSnapshot]

  /** Sends a friend request to `to`. */
  def sendFriendRequest(account: OnlineAccount, to: String): Future[Unit]

  /** Accepts an incoming friend request from `from`. */
  def acceptFriendRequest(account: OnlineAccount, from: String): Future[Unit]

  /** Declines an incoming friend request from `from`. */
  def declineFriendRequest(account: OnlineAccount, from: String): Future[Unit]

  /** Loads the direct message history with a friend. */
  def chatHistory(account: OnlineAccount, friend: String): Future[Seq[DirectMessage]]

  /** Sends a direct message to a friend. */
  def sendDirectMessage(account: OnlineAccount, friend: String, text: String): Future[DirectMessage]

  /** Sends a real-time match invitation to a friend. */
  def inviteToMatch(account: OnlineAccount, friend: String, matchId: String): Future[Unit]

  /**
   * Opens a real-time notification stream for the logged-in user (friend requests, direct messages).
   * Returns an [[AutoCloseable]] handle to close the stream on logout.
   */
  def subscribeEvents(account: OnlineAccount, onEvent: UserEvent => Unit): AutoCloseable

object OnlineSessions:

  /**
   * The players of a match started by a user: he comes first, then the others, each one only once.
   * @param creator the user that starts the match
   * @param others  the usernames of the other players, as the user has written them
   */
  def playersOf(creator: String, others: Seq[String]): Seq[String] =
    (creator +: others.map(AccountRules.normalize).filter(_.nonEmpty)).distinct
