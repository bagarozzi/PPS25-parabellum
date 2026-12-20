package it.unibo.parabellum
package server

import model.function.Direction
import protocol.{MatchUpdate, Protocol}
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.ClusterEvent
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity}
import org.apache.pekko.cluster.typed.{Cluster, Subscribe}
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.util.Timeout
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

/**
 * A node of the cluster. It starts the sharding of the matches and logs what happens in the cluster.
 * A node can also open the gateway, the door of the server for the clients, and run a smoke test:
 * a while after it starts, it starts some matches and talks to them, to show how the cluster
 * distributes them on the nodes and that commands, refusals and snapshots survive the trip between two nodes.
 */
object ClusterNode:

  sealed trait Command
  private case object SmokeTest extends Command
  private final case class MembershipChanged(event: ClusterEvent.MemberEvent) extends Command
  private final case class SmokeResult(
      matchId: String,
      started: MatchEntity.CommandResult,
      wrongPlayer: MatchEntity.CommandResult,
      snapshot: MatchEntity.SnapshotReply
  )
  private final case class SmokeReceived(matchId: String, result: Try[SmokeResult]) extends Command
  private final case class HttpBound(port: Int, result: Try[Http.ServerBinding]) extends Command

  /**
   * @param smokeTestAfter how long to wait, after the start, before the smoke test, if this node has to run it
   *                       (it gives the other nodes the time to join the cluster)
   * @param httpPort       the port of the gateway, if this node has to open it
   */
  def apply(smokeTestAfter: Option[FiniteDuration], httpPort: Option[Int]): Behavior[Command] =
    Behaviors.setup: context =>
      val system = context.system
      val selfAddress = Cluster(system).selfMember.address.toString

      val sharding = ClusterSharding(system)
      sharding.init(Entity(MatchEntity.TypeKey)(entityContext => MatchEntity(entityContext.entityId, selfAddress)))
      sharding.init(Entity(UserEntity.TypeKey)(entityContext => UserEntity(entityContext.entityId)))

      httpPort.foreach: port =>
        val hub = context.spawn(UpdatesHub(), "updates-hub")
        val userHub = context.spawn(UpdatesHub(UserEntity.topicName), "user-events-hub")
        val matches = ShardedMatches(system, hub, Timeout(5.seconds))
        val auth = AuthSettings.from(system.settings.config)
        if auth.tokenSecret == AuthSettings.DevelopmentSecret then
          context.log.warn(s"[$selfAddress] the tokens are signed with the secret of the development: set TOKEN_SECRET before using the server for real")
        val accounts = ShardedAccounts(system, userHub, auth.passwordIterations, Timeout(10.seconds))
        val tokens = Tokens(auth.tokenSecret, auth.tokenLifetime)
        val host = system.settings.config.getString("parabellum.http.host")
        val inspector = ClusterInspector.from(Cluster(system))
        // the HTTP module works with the classic actor system, that lives under the typed one
        val classic = system.classicSystem
        val handler = Route.toFunction(Gateway.routes(matches, accounts, tokens, inspector)(using classic))(using classic)
        context.pipeToSelf(Http(classic).newServerAt(host, port).bind(handler))(HttpBound(port, _))

      val memberEvents = context.messageAdapter[ClusterEvent.MemberEvent](MembershipChanged.apply)
      Cluster(system).subscriptions ! Subscribe(memberEvents, classOf[ClusterEvent.MemberEvent])

      def where(node: String): String =
        if node == selfAddress then "local" else "REMOTE: the messages crossed the network"

      Behaviors.withTimers: timers =>
        smokeTestAfter.foreach(delay => timers.startSingleTimer(SmokeTest, delay))

        Behaviors.receiveMessage:
          case MembershipChanged(event) =>
            context.log.info(s"[$selfAddress] cluster event: $event")
            Behaviors.same

          case SmokeTest =>
            given Timeout = Timeout(10.seconds)
            given ExecutionContext = context.executionContext
            (1 to 4).foreach: i =>
              val matchId = s"match-$i"
              val entity = sharding.entityRefFor(MatchEntity.TypeKey, matchId)
              val smoke =
                for
                  started <- entity.ask[MatchEntity.CommandResult](MatchEntity.Start(Seq("anna", "luca"), 2, _))
                  // anna plays first: a shot of luca has to be refused
                  wrongPlayer <- entity.ask[MatchEntity.CommandResult](MatchEntity.Shoot("luca", "0", Direction.Positive, _))
                  snapshot <- entity.ask[MatchEntity.SnapshotReply](MatchEntity.GetSnapshot(_))
                yield SmokeResult(matchId, started, wrongPlayer, snapshot)
              context.pipeToSelf(smoke)(SmokeReceived(matchId, _))
            Behaviors.same

          case SmokeReceived(matchId, Success(result)) =>
            val turnOf = result.snapshot.update
              .flatMap(json => Protocol.decodeServerMessage(json).toOption)
              .collect { case MatchUpdate(snapshot) => snapshot.turn.owner }
            context.log.info(
              s"[$selfAddress] $matchId lives on ${result.snapshot.node} (${where(result.snapshot.node)}): " +
                s"start = ${result.started}, shot of the wrong player = ${result.wrongPlayer}, turn of ${turnOf.getOrElse("nobody")}"
            )
            Behaviors.same

          case HttpBound(_, Success(binding)) =>
            context.log.info(s"[$selfAddress] gateway listening on ${binding.localAddress}")
            Behaviors.same

          case HttpBound(port, Failure(error)) =>
            context.log.error(s"[$selfAddress] the gateway could not listen on port $port: $error")
            Behaviors.same

          case SmokeReceived(matchId, Failure(error)) =>
            context.log.warn(s"[$selfAddress] smoke test of $matchId failed: $error")
            Behaviors.same
