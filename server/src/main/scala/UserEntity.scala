package it.unibo.parabellum
package server

import protocol.{DirectMessage, DirectMessageEvent, FriendsChanged, MatchInviteEvent, UserEvent}
import upickle.default.write
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.EntityTypeKey
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EventSourcedBehavior}

/**
 * The account of a person, as an entity of the cluster. The name of the user is the identifier of the entity,
 * so there is only one entity for each name, and only that entity can create the account of that name:
 * nobody can register a name that is already taken, not even two people at the same instant on two different nodes.
 *
 * The entity remembers its account and its friendships by event sourcing: what happens is written to the journal,
 * and the entity can be started again, on any node, from what is in the journal.
 * It only knows the hash of the password: checking a password is slow, and is done by who asks.
 */
object UserEntity:

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("User")

  /** The name of the topic where real-time notifications for a user are published. */
  def topicName(username: String): String = s"user-events-$username"

  sealed trait Command extends CborSerializable

  /** Creates the account, if it does not exist. */
  final case class Register(passwordHash: String, replyTo: ActorRef[RegisterResult]) extends Command

  /** Asks for the hash of the password, to check a password. */
  final case class GetPasswordHash(replyTo: ActorRef[PasswordHashReply]) extends Command

  /** Asks for the friends and the pending requests of this user. */
  final case class GetFriends(replyTo: ActorRef[FriendsReply]) extends Command

  /** Records that this user sends a friend request to `to` (or becomes friends immediately if `to` already asked). */
  final case class SendFriendRequest(to: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** Records that this user received a friend request from `from` (or becomes friends immediately if this user already asked). */
  final case class ReceiveFriendRequest(from: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** Accepts an incoming friend request from `from`. */
  final case class AcceptFriendRequest(from: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** Confirms on the other side that a friendship with `other` has been established. */
  final case class ConfirmFriend(other: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** Declines an incoming friend request from `from`. */
  final case class DeclineFriendRequest(from: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** Removes an outgoing friend request to `to` (for example when `to` declined it). */
  final case class CancelOutgoingRequest(to: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** Sends a direct message to `to`. Returns the sent `DirectMessage` or refusal. */
  final case class SendDirectMessage(to: String, text: String, replyTo: ActorRef[DirectMessageResult]) extends Command

  /** Receives a direct message from `from`. */
  final case class ReceiveDirectMessage(message: DirectMessage, replyTo: ActorRef[Unit]) extends Command

  /** Retrieves chat history with `other`. */
  final case class GetChatHistory(other: String, replyTo: ActorRef[ChatHistoryReply]) extends Command

  /** Delivers a real-time match invitation from a friend. */
  final case class ReceiveMatchInvite(from: String, matchId: String, replyTo: ActorRef[FriendActionResult]) extends Command

  /** @param registered whether the account has been created: it is not if it already existed */
  final case class RegisterResult(registered: Boolean) extends CborSerializable

  /** @param passwordHash the hash of the password, or nothing if there is no such account */
  final case class PasswordHashReply(passwordHash: Option[String]) extends CborSerializable

  /** The friends and pending requests of the user, sorted alphabetically. */
  final case class FriendsReply(friends: Seq[String], incoming: Seq[String], outgoing: Seq[String]) extends CborSerializable

  /** Outcome of sending a direct message. */
  final case class DirectMessageResult(message: Option[DirectMessage], refusal: Option[String]) extends CborSerializable

  /** Chat history messages with a friend. */
  final case class ChatHistoryReply(messages: Seq[DirectMessage]) extends CborSerializable

  /**
   * The outcome of a friendship command.
   * @param refusal       why the command was refused, if it was
   * @param becameFriends true when the command completed a friendship (acceptance or mutual request)
   */
  final case class FriendActionResult(refusal: Option[String], becameFriends: Boolean = false) extends CborSerializable

  object FriendActionResult:
    val Accepted: FriendActionResult = FriendActionResult(None, becameFriends = false)
    val BecameFriends: FriendActionResult = FriendActionResult(None, becameFriends = true)
    def refused(reason: String): FriendActionResult = FriendActionResult(Some(reason), becameFriends = false)

  /** What happens to an account, stored in the journal. */
  sealed trait Event extends CborSerializable
  final case class Registered(passwordHash: String) extends Event
  final case class FriendRequestSent(to: String) extends Event
  final case class FriendRequestReceived(from: String) extends Event
  final case class FriendAdded(user: String) extends Event
  final case class FriendRequestRemoved(user: String) extends Event
  final case class DirectMessageSent(message: DirectMessage) extends Event
  final case class DirectMessageReceived(message: DirectMessage) extends Event

  /** What the entity knows: its password hash (if registered) and its friendships. */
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
            case Register(passwordHash, replyTo) =>
              if !account.isRegistered then
                Effect.persist(Registered(passwordHash)).thenReply(replyTo)(_ => RegisterResult(true))
              else Effect.reply(replyTo)(RegisterResult(false))

            case GetPasswordHash(replyTo) =>
              Effect.reply(replyTo)(PasswordHashReply(account.passwordHash))

            case GetFriends(replyTo) =>
              Effect.reply(replyTo)(
                FriendsReply(account.friends.toSeq.sorted, account.incoming.toSeq.sorted, account.outgoing.toSeq.sorted)
              )

            case SendFriendRequest(to, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if to == username then Effect.reply(replyTo)(FriendActionResult.refused("you cannot add yourself as a friend"))
              else if account.friends.contains(to) then Effect.reply(replyTo)(FriendActionResult.refused(s"you are already friends with $to"))
              else if account.outgoing.contains(to) then Effect.reply(replyTo)(FriendActionResult.refused(s"friend request to $to already sent"))
              else if account.incoming.contains(to) then
                Effect.persist(FriendAdded(to)).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)
              else
                Effect.persist(FriendRequestSent(to)).thenReply(replyTo)(_ => FriendActionResult.Accepted)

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
              else if !account.incoming.contains(from) then
                Effect.reply(replyTo)(FriendActionResult.refused(s"there is no friend request from $from"))
              else
                Effect.persist(FriendAdded(from)).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)

            case ConfirmFriend(other, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if account.friends.contains(other) then Effect.reply(replyTo)(FriendActionResult.BecameFriends)
              else
                Effect.persist(FriendAdded(other)).thenRun((_: Account) => notifyUser(FriendsChanged())).thenReply(replyTo)(_ => FriendActionResult.BecameFriends)

            case DeclineFriendRequest(from, replyTo) =>
              if !account.isRegistered then Effect.reply(replyTo)(FriendActionResult.refused("account does not exist"))
              else if !account.incoming.contains(from) then
                Effect.reply(replyTo)(FriendActionResult.refused(s"there is no friend request from $from"))
              else
                Effect.persist(FriendRequestRemoved(from)).thenReply(replyTo)(_ => FriendActionResult.Accepted)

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
                Effect.reply(replyTo)(FriendActionResult.Accepted),
        eventHandler = (account, event) =>
          event match
            case Registered(passwordHash) => account.copy(passwordHash = Some(passwordHash))
            case FriendRequestSent(to) => account.copy(outgoing = account.outgoing + to)
            case FriendRequestReceived(from) => account.copy(incoming = account.incoming + from)
            case FriendAdded(user) =>
              account.copy(friends = account.friends + user, incoming = account.incoming - user, outgoing = account.outgoing - user)
            case FriendRequestRemoved(user) =>
              account.copy(incoming = account.incoming - user, outgoing = account.outgoing - user)
            case DirectMessageSent(dm) =>
              val cur = account.messages.getOrElse(dm.to, Vector.empty)
              account.copy(messages = account.messages.updated(dm.to, (cur :+ dm).takeRight(50)))
            case DirectMessageReceived(dm) =>
              val cur = account.messages.getOrElse(dm.from, Vector.empty)
              account.copy(messages = account.messages.updated(dm.from, (cur :+ dm).takeRight(50)))
      )
