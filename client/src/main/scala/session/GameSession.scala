package it.unibo.parabellum
package session

import model.function.Direction
import protocol.{AccountRules, DirectMessage, FriendsSnapshot, UserEvent}
import view.View
import scala.concurrent.Future

/** Active match session (local or remote) feeding updates to a [[View]]. */
trait GameSession:
  def submit(expression: String, direction: Direction): Unit
  def sendChat(text: String): Unit = ()
  def close(): Unit

/** Factory for local single-machine matches and shooting range sessions. */
trait SessionFactory:
  def newMatch(players: Seq[String], soldiers: Int, view: View): GameSession
  def shootingRange(view: View): GameSession

/** Logged-in online account holding the server address and JWT bearer token. */
case class OnlineAccount(server: String, username: String, token: String)

class LoginExpired extends Exception("Your login has expired: log in again")

/** Client API for authentication, friends, direct chat, invitations, and online matches. */
trait OnlineSessions:
  def register(server: String, username: String, password: String): Future[Unit]
  def login(server: String, username: String, password: String): Future[OnlineAccount]
  def create(account: OnlineAccount, matchId: String, others: Seq[String], soldiers: Int, view: View): Future[GameSession]
  def join(account: OnlineAccount, matchId: String, view: View): Future[GameSession]
  def friends(account: OnlineAccount): Future[FriendsSnapshot]
  def sendFriendRequest(account: OnlineAccount, to: String): Future[Unit]
  def acceptFriendRequest(account: OnlineAccount, from: String): Future[Unit]
  def declineFriendRequest(account: OnlineAccount, from: String): Future[Unit]
  def chatHistory(account: OnlineAccount, friend: String): Future[Seq[DirectMessage]]
  def sendDirectMessage(account: OnlineAccount, friend: String, text: String): Future[DirectMessage]
  def inviteToMatch(account: OnlineAccount, friend: String, matchId: String): Future[Unit]
  def subscribeEvents(account: OnlineAccount, onEvent: UserEvent => Unit): AutoCloseable

object OnlineSessions:
  /** Match players with the creator first, normalized and deduplicated. */
  def playersOf(creator: String, others: Seq[String]): Seq[String] =
    (creator +: others.map(AccountRules.normalize).filter(_.nonEmpty)).distinct
