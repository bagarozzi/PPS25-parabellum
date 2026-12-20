package it.unibo.parabellum
package server

import protocol.{AccountRules, FriendsSnapshot, MatchIds}
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, DispatcherSelector}
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.util.Timeout
import scala.concurrent.{ExecutionContext, Future}

/**
 * The accounts of the cluster: every one is an entity, wherever the cluster has put it.
 * The passwords are hashed here, on a pool of threads made for slow work, and never inside an entity.
 *
 * @param system             the actor system of this node
 * @param userHub            the followers of user events connected to this node
 * @param passwordIterations the iterations of the function that hashes the passwords
 * @param askTimeout         how long to wait for the answer of an account
 */
class ShardedAccounts(system: ActorSystem[?], userHub: ActorRef[UpdatesHub.Command], passwordIterations: Int, askTimeout: Timeout)
    extends AccountService:

  private given Timeout = askTimeout
  private given ExecutionContext = system.dispatchers.lookup(DispatcherSelector.blocking())

  private val sharding = ClusterSharding(system)

  private def entity(username: String) = sharding.entityRefFor(UserEntity.TypeKey, username)

  override def register(username: String, password: String): Future[Boolean] =
    if !AccountRules.isValidUsername(username) then Future.successful(false)
    else
      for
        hash <- Future(PasswordHasher.hash(password, passwordIterations))
        result <- entity(username).ask[UserEntity.RegisterResult](UserEntity.Register(hash, _))
      yield result.registered

  override def authenticate(username: String, password: String): Future[Boolean] =
    if !AccountRules.isValidUsername(username) then Future.successful(false)
    else
      entity(username).ask[UserEntity.PasswordHashReply](UserEntity.GetPasswordHash(_)).flatMap:
        case UserEntity.PasswordHashReply(Some(stored)) => Future(PasswordHasher.verify(password, stored))
        case _ => Future.successful(false)

  override def exists(username: String): Future[Boolean] =
    if !AccountRules.isValidUsername(username) then Future.successful(false)
    else entity(username).ask[UserEntity.PasswordHashReply](UserEntity.GetPasswordHash(_)).map(_.passwordHash.isDefined)

  override def friends(username: String): Future[FriendsSnapshot] =
    entity(username)
      .ask[UserEntity.FriendsReply](UserEntity.GetFriends(_))
      .map(reply => FriendsSnapshot(reply.friends, reply.incoming, reply.outgoing))

  override def sendFriendRequest(from: String, to: String): Future[Either[String, Unit]] =
    if !AccountRules.isValidUsername(to) then Future.successful(Left(AccountRules.UsernameRule))
    else if from == to then Future.successful(Left("you cannot add yourself as a friend"))
    else
      exists(to).flatMap: targetExists =>
        if !targetExists then Future.successful(Left(s"there is no account called $to"))
        else
          entity(from).ask[UserEntity.FriendActionResult](UserEntity.SendFriendRequest(to, _)).flatMap: result =>
            result.refusal match
              case Some(reason) => Future.successful(Left(reason))
              case None =>
                val notifyTarget =
                  if result.becameFriends then entity(to).ask[UserEntity.FriendActionResult](UserEntity.ConfirmFriend(from, _))
                  else entity(to).ask[UserEntity.FriendActionResult](UserEntity.ReceiveFriendRequest(from, _))
                notifyTarget.map(_ => Right(()))

  override def acceptFriendRequest(username: String, from: String): Future[Either[String, Unit]] =
    if !AccountRules.isValidUsername(from) then Future.successful(Left(AccountRules.UsernameRule))
    else
      entity(username).ask[UserEntity.FriendActionResult](UserEntity.AcceptFriendRequest(from, _)).flatMap: result =>
        result.refusal match
          case Some(reason) => Future.successful(Left(reason))
          case None =>
            entity(from).ask[UserEntity.FriendActionResult](UserEntity.ConfirmFriend(username, _)).map(_ => Right(()))

  override def declineFriendRequest(username: String, from: String): Future[Either[String, Unit]] =
    if !AccountRules.isValidUsername(from) then Future.successful(Left(AccountRules.UsernameRule))
    else
      entity(username).ask[UserEntity.FriendActionResult](UserEntity.DeclineFriendRequest(from, _)).flatMap: result =>
        result.refusal match
          case Some(reason) => Future.successful(Left(reason))
          case None =>
            entity(from).ask[UserEntity.FriendActionResult](UserEntity.CancelOutgoingRequest(username, _)).map(_ => Right(()))

  override def chatHistory(username: String, other: String): Future[Seq[protocol.DirectMessage]] =
    entity(username).ask[UserEntity.ChatHistoryReply](UserEntity.GetChatHistory(other, _)).map(_.messages)

  override def sendDirectMessage(from: String, to: String, text: String): Future[Either[String, protocol.DirectMessage]] =
    if !AccountRules.isValidUsername(to) then Future.successful(Left(AccountRules.UsernameRule))
    else
      entity(from).ask[UserEntity.DirectMessageResult](UserEntity.SendDirectMessage(to, text, _)).flatMap: result =>
        result.refusal match
          case Some(reason) => Future.successful(Left(reason))
          case None =>
            result.message match
              case Some(dm) =>
                entity(to).ask[Unit](UserEntity.ReceiveDirectMessage(dm, _)).map(_ => Right(dm))
              case None => Future.successful(Left("unexpected error sending message"))

  override def follow(username: String, subscriber: ActorRef[String]): Unit =
    userHub ! UpdatesHub.Follow(username, subscriber)

  override def unfollow(username: String, subscriber: ActorRef[String]): Unit =
    userHub ! UpdatesHub.Unfollow(username, subscriber)

  override def inviteToMatch(from: String, to: String, matchId: String): Future[Either[String, Unit]] =
    if !AccountRules.isValidUsername(to) then Future.successful(Left(AccountRules.UsernameRule))
    else if !MatchIds.isValid(matchId) then Future.successful(Left(MatchIds.Rule))
    else
      entity(to)
        .ask[UserEntity.FriendActionResult](UserEntity.ReceiveMatchInvite(from, matchId, _))
        .map(result => result.refusal.toLeft(()))
