package it.unibo.parabellum
package server

import protocol.ClusterStatusSnapshot
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.{ClusterEvent, MemberStatus}
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity}
import org.apache.pekko.cluster.typed.{Cluster, Subscribe}
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.util.Timeout
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

/** Marker trait for messages and events serialized with Jackson CBOR (bound in `application.conf`). */
trait CborSerializable

/** Exposes cluster membership health and reachability to the HTTP gateway. */
trait ClusterInspector:
  def isHealthy: Boolean
  def status(): ClusterStatusSnapshot

object ClusterInspector:
  val Local: ClusterInspector = new ClusterInspector:
    override def isHealthy: Boolean = true
    override def status(): ClusterStatusSnapshot =
      ClusterStatusSnapshot("local", "Up", Some("local"), Seq("local"), Seq.empty)

  def from(cluster: Cluster): ClusterInspector = new ClusterInspector:
    private def isUp(status: MemberStatus): Boolean = status == MemberStatus.Up || status == MemberStatus.WeaklyUp

    override def isHealthy: Boolean = isUp(cluster.selfMember.status)

    override def status(): ClusterStatusSnapshot =
      val state = cluster.state
      val self = cluster.selfMember
      val unreachable = state.unreachable
      val up = state.members.toSeq
        .filter(m => isUp(m.status) && !unreachable.contains(m))
        .map(_.address.toString)
        .sorted
      ClusterStatusSnapshot(
        selfAddress = self.address.toString,
        selfStatus = self.status.toString,
        leader = state.leader.map(_.toString),
        upMembers = up,
        unreachable = unreachable.toSeq.map(_.address.toString).sorted
      )

/** Root guardian of a cluster node: initializes Cluster Sharding, PubSub hubs, and HTTP/WebSocket Gateway. */
object ClusterNode:

  sealed trait Command
  private final case class MembershipChanged(event: ClusterEvent.MemberEvent) extends Command
  private final case class HttpBound(port: Int, result: Try[Http.ServerBinding]) extends Command

  def apply(httpPort: Option[Int]): Behavior[Command] =
    Behaviors.setup: context =>
      val system = context.system
      val selfAddress = Cluster(system).selfMember.address.toString

      val sharding = ClusterSharding(system)
      sharding.init(Entity(MatchEntity.TypeKey)(ctx => MatchEntity(ctx.entityId, selfAddress)))
      sharding.init(Entity(UserEntity.TypeKey)(ctx => UserEntity(ctx.entityId)))

      httpPort.foreach: port =>
        val matchHub = context.spawn(UpdatesHub(), "updates-hub")
        val userHub = context.spawn(UpdatesHub(UserEntity.topicName), "user-events-hub")
        val matches = ShardedMatches(system, matchHub, Timeout(5.seconds))
        val auth = AuthSettings.from(system.settings.config)
        if auth.tokenSecret == AuthSettings.DevelopmentSecret then
          context.log.warn(s"[$selfAddress] Using development TOKEN_SECRET; set TOKEN_SECRET in production")
        val accounts = ShardedAccounts(system, userHub, auth.passwordIterations, Timeout(10.seconds))
        val tokens = Tokens(auth.tokenSecret, auth.tokenLifetime)
        val host = system.settings.config.getString("parabellum.http.host")
        val inspector = ClusterInspector.from(Cluster(system))
        val classic = system.classicSystem
        val handler = Route.toFunction(Gateway.routes(matches, accounts, tokens, inspector)(using classic))(using classic)
        context.pipeToSelf(Http(classic).newServerAt(host, port).bind(handler))(HttpBound(port, _))

      val memberEvents = context.messageAdapter[ClusterEvent.MemberEvent](MembershipChanged.apply)
      Cluster(system).subscriptions ! Subscribe(memberEvents, classOf[ClusterEvent.MemberEvent])

      Behaviors.receiveMessage:
        case MembershipChanged(event) =>
          context.log.info(s"[$selfAddress] cluster event: $event")
          Behaviors.same
        case HttpBound(_, Success(binding)) =>
          context.log.info(s"[$selfAddress] gateway listening on ${binding.localAddress}")
          Behaviors.same
        case HttpBound(port, Failure(error)) =>
          context.log.error(s"[$selfAddress] failed to bind gateway on port $port: $error")
          Behaviors.same
