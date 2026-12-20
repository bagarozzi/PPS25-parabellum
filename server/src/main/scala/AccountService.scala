package it.unibo.parabellum
package server

import protocol.FriendsSnapshot
import org.apache.pekko.actor.typed.ActorRef
import scala.concurrent.Future

/**
 * What the gateway needs from the accounts: it does not need to know that they are entities of a cluster.
 * The usernames it gets have already been normalized and checked against the rules of the usernames.
 */
trait AccountService:

  /** Creates an account. Gives false if the username is already taken. */
  def register(username: String, password: String): Future[Boolean]

  /** Checks the credentials of a person. */
  def authenticate(username: String, password: String): Future[Boolean]

  /** Whether an account with that username exists. */
  def exists(username: String): Future[Boolean]

  /** The friends and pending requests of the user. */
  def friends(username: String): Future[FriendsSnapshot]

  /** Sends a friend request from `from` to `to`. Returns `Left(reason)` if refused. */
  def sendFriendRequest(from: String, to: String): Future[Either[String, Unit]]

  /** Accepts an incoming friend request from `from` to `username`. Returns `Left(reason)` if refused. */
  def acceptFriendRequest(username: String, from: String): Future[Either[String, Unit]]

  /** Declines an incoming friend request from `from` to `username`. Returns `Left(reason)` if refused. */
  def declineFriendRequest(username: String, from: String): Future[Either[String, Unit]]

  /** Loads the direct message history with `other`. */
  def chatHistory(username: String, other: String): Future[Seq[protocol.DirectMessage]]

  /** Sends a direct message to `to`. Returns `Left(reason)` if refused. */
  def sendDirectMessage(from: String, to: String, text: String): Future[Either[String, protocol.DirectMessage]]

  /** Invites a friend `to` to join `matchId`. Returns `Left(reason)` if refused. */
  def inviteToMatch(from: String, to: String, matchId: String): Future[Either[String, Unit]]

  /** Subscribes `subscriber` to real-time `UserEvent` JSON notifications for `username`. */
  def follow(username: String, subscriber: ActorRef[String]): Unit

  /** Unsubscribes `subscriber` from `username`'s real-time notifications. */
  def unfollow(username: String, subscriber: ActorRef[String]): Unit
