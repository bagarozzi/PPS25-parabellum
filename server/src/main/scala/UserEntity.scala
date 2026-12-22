package it.unibo.parabellum
package server

import protocol.{AccountRules, DirectMessage, DirectMessageEvent, FriendsChanged, FriendsSnapshot, MatchIds, MatchInviteEvent, UserEvent}
import upickle.default.write
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, DispatcherSelector}
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, EntityTypeKey}
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EventSourcedBehavior}
import org.apache.pekko.util.Timeout
import scala.concurrent.{ExecutionContext, Future}

/**
 * Single-writer sharded account entity.
 * Persists registration, friendships, and direct messages via event sourcing,
 * and pushes real-time social notifications over Distributed PubSub.
 */
object UserEntity:

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("User")
  def topicName(username: String): String = s"user-events-$username"

  sealed trait Command extends CborSerializable
  final case class Register(passwordHash: String, replyTo: ActorRef[RegisterResult]) extends Command
  final case class GetPasswordHash(replyTo: ActorRef[PasswordHashReply]) extends Command
  final case class GetFriends(replyTo: ActorRef[FriendsReply]) extends Command
  final case class SendFriendRequest(to: String, replyTo: ActorRef[FriendActionResult]) extends Command
  final case class ReceiveFriendRequest(from: String, replyTo: ActorRef[FriendActionResult]) extends Command
  final case class AcceptFriendRequest(from: String, replyTo: ActorRef[FriendActionResult]) extends Command
  final case class ConfirmFriend(other: String, replyTo: ActorRef[FriendActionResult]) extends Command
  final case class DeclineFriendRequest(from: String, replyTo: ActorRef[FriendActionResult]) extends Command
  final case class CancelOutgoingRequest(to: String, replyTo: ActorRef[FriendActionResult]) extends Command
  final case class SendDirectMessage(to: String, text: String, replyTo: ActorRef[DirectMessageResult]) extends Command
  final case class ReceiveDirectMessage(message: DirectMessage, replyTo: ActorRef[Unit]) extends Command
  final case class GetChatHistory(other: String, replyTo: ActorRef[ChatHistoryReply]) extends Command
  final case class ReceiveMatchInvite(from: String, matchId: String, replyTo: ActorRef[FriendActionResult]) extends Command

  final case class RegisterResult(registered: Boolean) extends CborSerializable
  final case class PasswordHashReply(passwordHash: Option[String]) extends CborSerializable
  final case class FriendsReply(friends: Seq[String], incoming: Seq[String], outgoing: Seq[String]) extends CborSerializable
  final case class DirectMessageResult(message: Option[DirectMessage], refusal: Option[String]) extends CborSerializable
  final case class ChatHistoryReply(messages: Seq[DirectMessage]) extends CborSerializable

  final case class FriendActionResult(refusal: Option[String], becameFriends: Boolean = false) extends CborSerializable
  object FriendActionResult:
    val Accepted: FriendActionResult = FriendActionResult(None)
    val BecameFriends: FriendActionResult = FriendActionResult(None, becameFriends = true)
    def refused(reason: String): FriendActionResult = FriendActionResult(Some(reason))

  sealed trait Event extends CborSerializable
  final case class Registered(passwordHash: String) extends Event
  final case class FriendRequestSent(to: String) extends Event
  final case class FriendRequestReceived(from: String) extends Event
  final case class FriendAdded(user: String) extends Event
  final case class FriendRequestRemoved(user: String) extends Event
  final case class DirectMessageSent(message: DirectMessage) extends Event
  final case class DirectMessageReceived(message: DirectMessage) extends Event

  final case class Account(
      passwordHash: Option[String],
      friends: Set[String] = Set.empty,
      incoming: Set[String] = Set.empty,
      outgoing: Set[String] = Set.empty,
      messages: Map[String, Vector[DirectMessage]] = Map.empty
  ) extends CborSerializable:
    def isRegistered: Boolean = passwordHash.isDefined

  def apply(username: String): Behavior[Command] =
    Behaviors.setup: context =>
      val topic = context.spawn(Topic[String](topicName(username)), "user-events")
      def notifyUser(event: UserEvent): Unit = topic ! Topic.Publish(write[UserEvent](event))

      EventSourcedBehavior[Command, Event, Account](
        persistenceId = PersistenceId(TypeKey.name, username),
        emptyState = Account(None),
        commandHandler = (account, command) =>
          command match
            case Register(hash, replyTo) =>
              if !account.isRegistered then Effect.persist(Registered(hash)).thenReply(replyTo)(_ => RegisterResult(true))
              else Effect.reply(replyTo)(RegisterResult(false))

            case GetPasswordHash(replyTo) => Effect.reply(replyTo)(PasswordHashReply(account.passwordHash))

            case GetFriends(replyTo) =>
              Effect.reply(replyTo)(FriendsReply(account.friends.toSeq.sorted, account.incoming.toSeq.sorted, account.outgoing.toSeq.sorted))

            case SendFriendRequest(to, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if to == username then Effect.reply(replyTo)(FriendActionResult.refused("you cannot add yourself as a friend"))
              else if account.friends.contains(to) then Effect.reply(replyTo)(FriendActionResult.refused(s"you are already friends with $to"))
              else if account.outgoing.contains(to) then Effect.reply(replyTo)(FriendActionResult.refused(s"friend request to $to already sent"))
              else if account.incoming.contains(to) then Effect.persist(FriendAdded(to)).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)
              else Effect.persist(FriendRequestSent(to)).thenReply(replyTo)(_ => FriendActionResult.Accepted)

            case ReceiveFriendRequest(from, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if account.friends.contains(from) then Effect.reply(replyTo)(FriendActionResult.BecameFriends)
              else if account.outgoing.contains(from) then
                Effect.persist(FriendAdded(from)).thenRun((_: Account) => notifyUser(FriendsChanged())).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)
              else if account.incoming.contains(from) then Effect.reply(replyTo)(FriendActionResult.Accepted)
              else
                Effect.persist(FriendRequestReceived(from)).thenRun((_: Account) => notifyUser(FriendsChanged())).thenReply(replyTo)(_ => FriendActionResult.Accepted)

            case AcceptFriendRequest(from, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if !account.incoming.contains(from) then Effect.reply(replyTo)(FriendActionResult.refused(s"there is no friend request from $from"))
              else Effect.persist(FriendAdded(from)).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)

            case ConfirmFriend(other, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if account.friends.contains(other) then Effect.reply(replyTo)(FriendActionResult.BecameFriends)
              else Effect.persist(FriendAdded(other)).thenRun((_: Account) => notifyUser(FriendsChanged())).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)

            case DeclineFriendRequest(from, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if !account.incoming.contains(from) then Effect.reply(replyTo)(FriendActionResult.refused(s"there is no friend request from $from"))
              else Effect.persist(FriendRequestRemoved(from)).thenReply(replyTo)(_ => FriendActionResult.Accepted)

            case CancelOutgoingRequest(to, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if account.outgoing.contains(to) then
                Effect.persist(FriendRequestRemoved(to)).thenRun((_: Account) => notifyUser(FriendsChanged())).thenReply(replyTo)(_ => FriendActionResult.Accepted)
              else Effect.reply(replyTo)(FriendActionResult.Accepted)

            case SendDirectMessage(to, text, replyTo) =>
              val trimmed = text.trim
              if !account.isRegistered then Effect.reply(replyTo)(DirectMessageResult(None, Some("account does not exist")))
              else if !account.friends.contains(to) then Effect.reply(replyTo)(DirectMessageResult(None, Some(s"you are not friends with $to")))
              else if trimmed.isEmpty then Effect.reply(replyTo)(DirectMessageResult(None, Some("message cannot be empty")))
              else
                val dm = DirectMessage(username, to, trimmed.take(300), System.currentTimeMillis())
                Effect.persist(DirectMessageSent(dm)).thenReply(replyTo)(_ => DirectMessageResult(Some(dm), None))

            case ReceiveDirectMessage(dm, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(())
              else Effect.persist(DirectMessageReceived(dm)).thenRun((_: Account) => notifyUser(DirectMessageEvent(dm))).thenReply(replyTo)(_ => ())

            case GetChatHistory(other, replyTo) =>
              Effect.reply(replyTo)(ChatHistoryReply(account.messages.getOrElse(other, Vector.empty)))

            case ReceiveMatchInvite(from, matchId, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if !account.friends.contains(from) then Effect.reply(replyTo)(FriendActionResult.refused(s"you are not friends with $username"))
              else
                notifyUser(MatchInviteEvent(from, matchId))
                Effect.reply(replyTo)(FriendActionResult.Accepted)
        ,
        eventHandler = (account, event) =>
          event match
            case Registered(hash)             => account.copy(passwordHash = Some(hash))
            case FriendRequestSent(to)        => account.copy(outgoing = account.outgoing + to)
            case FriendRequestReceived(from)  => account.copy(incoming = account.incoming + from)
            case FriendAdded(user)            => account.copy(friends = account.friends + user, incoming = account.incoming - user, outgoing = account.outgoing - user)
            case FriendRequestRemoved(user)   => account.copy(incoming = account.incoming - user, outgoing = account.outgoing - user)
            case DirectMessageSent(dm)        => account.copy(messages = appendMessage(account.messages, dm.to, dm))
            case DirectMessageReceived(dm)    => account.copy(messages = appendMessage(account.messages, dm.from, dm))
      )

  private def appendMessage(all: Map[String, Vector[DirectMessage]], peer: String, dm: DirectMessage): Map[String, Vector[DirectMessage]] =
    all.updated(peer, (all.getOrElse(peer, Vector.empty) :+ dm).takeRight(50))

// ---------------------------------------------------------------- gateway service facade

trait AccountService:
  def register(username: String, password: String): Future[Boolean]
  def authenticate(username: String, password: String): Future[Boolean]
  def exists(username: String): Future[Boolean]
  def friends(username: String): Future[FriendsSnapshot]
  def sendFriendRequest(from: String, to: String): Future[Either[String, Unit]]
  def acceptFriendRequest(username: String, from: String): Future[Either[String, Unit]]
  def declineFriendRequest(username: String, from: String): Future[Either[String, Unit]]
  def chatHistory(username: String, other: String): Future[Seq[DirectMessage]]
  def sendDirectMessage(from: String, to: String, text: String): Future[Either[String, DirectMessage]]
  def inviteToMatch(from: String, to: String, matchId: String): Future[Either[String, Unit]]
  def follow(username: String, subscriber: ActorRef[String]): Unit
  def unfollow(username: String, subscriber: ActorRef[String]): Unit

/** Sharded account service; PBKDF2 hashing runs on Pekko's blocking dispatcher so actors never block. */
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
        case _                                          => Future.successful(false)

  override def exists(username: String): Future[Boolean] =
    if !AccountRules.isValidUsername(username) then Future.successful(false)
    else entity(username).ask[UserEntity.PasswordHashReply](UserEntity.GetPasswordHash(_)).map(_.passwordHash.isDefined)

  override def friends(username: String): Future[FriendsSnapshot] =
    entity(username).ask[UserEntity.FriendsReply](UserEntity.GetFriends(_)).map(r => FriendsSnapshot(r.friends, r.incoming, r.outgoing))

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
                val notify =
                  if result.becameFriends then entity(to).ask[UserEntity.FriendActionResult](UserEntity.ConfirmFriend(from, _))
                  else entity(to).ask[UserEntity.FriendActionResult](UserEntity.ReceiveFriendRequest(from, _))
                notify.map(_ => Right(()))

  override def acceptFriendRequest(username: String, from: String): Future[Either[String, Unit]] =
    friendReply(from, entity(username).ask[UserEntity.FriendActionResult](UserEntity.AcceptFriendRequest(from, _))) {
      entity(from).ask[UserEntity.FriendActionResult](UserEntity.ConfirmFriend(username, _))
    }

  override def declineFriendRequest(username: String, from: String): Future[Either[String, Unit]] =
    friendReply(from, entity(username).ask[UserEntity.FriendActionResult](UserEntity.DeclineFriendRequest(from, _))) {
      entity(from).ask[UserEntity.FriendActionResult](UserEntity.CancelOutgoingRequest(username, _))
    }

  override def chatHistory(username: String, other: String): Future[Seq[DirectMessage]] =
    entity(username).ask[UserEntity.ChatHistoryReply](UserEntity.GetChatHistory(other, _)).map(_.messages)

  override def sendDirectMessage(from: String, to: String, text: String): Future[Either[String, DirectMessage]] =
    if !AccountRules.isValidUsername(to) then Future.successful(Left(AccountRules.UsernameRule))
    else
      entity(from).ask[UserEntity.DirectMessageResult](UserEntity.SendDirectMessage(to, text, _)).flatMap: result =>
        (result.refusal, result.message) match
          case (Some(reason), _) => Future.successful(Left(reason))
          case (None, Some(dm))  => entity(to).ask[Unit](UserEntity.ReceiveDirectMessage(dm, _)).map(_ => Right(dm))
          case _                 => Future.successful(Left("unexpected error sending message"))

  override def inviteToMatch(from: String, to: String, matchId: String): Future[Either[String, Unit]] =
    if !AccountRules.isValidUsername(to) then Future.successful(Left(AccountRules.UsernameRule))
    else if !MatchIds.isValid(matchId) then Future.successful(Left(MatchIds.Rule))
    else entity(to).ask[UserEntity.FriendActionResult](UserEntity.ReceiveMatchInvite(from, matchId, _)).map(_.refusal.toLeft(()))

  override def follow(username: String, subscriber: ActorRef[String]): Unit = userHub ! UpdatesHub.Follow(username, subscriber)
  override def unfollow(username: String, subscriber: ActorRef[String]): Unit = userHub ! UpdatesHub.Unfollow(username, subscriber)

  private def friendReply(other: String, first: => Future[UserEntity.FriendActionResult])(
      onAccepted: => Future[UserEntity.FriendActionResult]
  ): Future[Either[String, Unit]] =
    if !AccountRules.isValidUsername(other) then Future.successful(Left(AccountRules.UsernameRule))
    else
      first.flatMap: result =>
        result.refusal match
          case Some(reason) => Future.successful(Left(reason))
          case None         => onAccepted.map(_ => Right(()))
