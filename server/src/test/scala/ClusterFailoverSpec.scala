package it.unibo.parabellum
package server

import model.function.Direction
import protocol.{MatchUpdate, Protocol}
import snapshot.GameSnapshot
import com.typesafe.config.{Config, ConfigFactory}
import org.apache.pekko.actor.{ActorSystem as ClassicActorSystem}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.MemberStatus
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.cluster.typed.{Cluster, Leave}
import org.apache.pekko.persistence.jdbc.testkit.scaladsl.SchemaUtils
import org.apache.pekko.util.Timeout
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.time.{Millis, Seconds, Span}
import scala.concurrent.Await
import scala.concurrent.duration.*

class ClusterFailoverSpec extends AnyFlatSpec with BeforeAndAfterAll with Eventually:

  override given patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(30, Seconds), interval = Span(250, Millis))

  private given askTimeout: Timeout = Timeout(10.seconds)

  private val Ports = Seq(12551, 12552, 12553)
  private val SystemName = "FailoverTestCluster"

  private val sharedJdbcConfig: Config =
    ConfigFactory
      .parseString(
        s"""
           |pekko.cluster.seed-nodes = [
           |  "pekko://$SystemName@127.0.0.1:12551",
           |  "pekko://$SystemName@127.0.0.1:12552"
           |]
           |pekko.cluster.split-brain-resolver.stable-after = 3s
           |pekko.cluster.sharding.number-of-shards = 30
           |slick.profile = "slick.jdbc.H2Profile$$"
           |slick.db.driver = "org.h2.Driver"
           |slick.db.url = "jdbc:h2:mem:parabellum_failover_test;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1"
           |slick.db.user = "sa"
           |slick.db.password = ""
         """.stripMargin
      )
      .withFallback(ConfigFactory.load())

  private var systems: Map[Int, ActorSystem[ClusterNode.Command]] = Map.empty

  override def beforeAll(): Unit =
    given schemaSys: ClassicActorSystem =
      ClassicActorSystem(
        "failover-schema",
        ConfigFactory.parseString("pekko.actor.provider = local").withFallback(sharedJdbcConfig)
      )
    try Await.result(SchemaUtils.createIfNotExists(), 20.seconds)
    finally Await.result(schemaSys.terminate(), 10.seconds)

    systems = Ports.map { port =>
      val cfg = ConfigFactory
        .parseString(s"pekko.remote.artery.canonical.port = $port")
        .withFallback(sharedJdbcConfig)
      port -> ActorSystem(ClusterNode(smokeTestAfter = None, httpPort = None), SystemName, cfg)
    }.toMap

    eventually {
      systems.values.foreach { sys =>
        val up = Cluster(sys).state.members.count(_.status == MemberStatus.Up)
        assert(up == Ports.size)
      }
    }

  override def afterAll(): Unit =
    systems.values.foreach(_.terminate())
    systems.values.foreach(sys => Await.result(sys.whenTerminated, 20.seconds))

  private def decodeSnapshot(reply: MatchEntity.SnapshotReply): GameSnapshot =
    val json = reply.update.getOrElse(fail("expected started match snapshot"))
    Protocol.decodeServerMessage(json) match
      case Right(MatchUpdate(snap)) => snap
      case other                    => fail(s"expected MatchUpdate, got $other")

  "A 3-node Parabellum cluster" should "distribute sharded matches across nodes and recover a persisted match when its host node leaves" in {
    val node1 = systems(12551)
    val sharding1 = ClusterSharding(node1)

    // Start several matches through node1 and verify location-transparent sharding across multiple nodes
    val matchIds = (1 to 8).map(i => s"cluster-match-$i")
    val hosts = matchIds.map { id =>
      val ref = sharding1.entityRefFor(MatchEntity.TypeKey, id)
      val started = Await.result(ref.ask[MatchEntity.CommandResult](MatchEntity.Start(Seq("anna", "luca"), 1, _)), 10.seconds)
      assert(started == MatchEntity.CommandResult.Accepted)
      val snap = Await.result(ref.ask[MatchEntity.SnapshotReply](MatchEntity.GetSnapshot(_)), 10.seconds)
      id -> snap.node
    }.toMap

    assert(hosts.values.toSet.size >= 2, s"expected matches distributed across >= 2 nodes, got $hosts")

    // Pick a match hosted on node 12553 (or 12552, i.e. not node 12551) so node 12551 remains our client entry point
    val (targetMatchId, originalHost) = hosts
      .find { case (_, host) => !host.endsWith(":12551") }
      .getOrElse(fail(s"expected at least one match on a remote node: $hosts"))

    val targetPort = originalHost.split(":").last.toInt
    val entityViaNode1 = sharding1.entityRefFor(MatchEntity.TypeKey, targetMatchId)

    // Complete Turn 1 ("anna" shoots flat shot; wait until projectile lands or match ends so event is persisted to JDBC)
    val shotResult = Await.result(
      entityViaNode1.ask[MatchEntity.CommandResult](MatchEntity.Shoot("anna", "0", Direction.Positive, _)),
      10.seconds
    )
    assert(shotResult == MatchEntity.CommandResult.Accepted)

    var persistedAfterTurn1: GameSnapshot = null
    eventually {
      val reply = Await.result(entityViaNode1.ask[MatchEntity.SnapshotReply](MatchEntity.GetSnapshot(_)), 5.seconds)
      val snap = decodeSnapshot(reply)
      assert(snap.projectile.isEmpty && (snap.turn.owner == "luca" || snap.winner.isDefined))
      persistedAfterTurn1 = snap
    }

    // Remove the hosting node from the cluster and verify automatic recovery on a surviving node
    val departingSystem = systems(targetPort)
    Cluster(departingSystem).manager ! Leave(Cluster(departingSystem).selfMember.address)

    eventually {
      val status = ClusterInspector.from(Cluster(node1)).status()
      assert(status.upMembers.size == 2 && !status.upMembers.contains(originalHost))
    }

    eventually {
      val recovered = Await.result(entityViaNode1.ask[MatchEntity.SnapshotReply](MatchEntity.GetSnapshot(_)), 5.seconds)
      assert(recovered.node != originalHost, s"expected match to migrate off $originalHost")
      val recoveredSnap = decodeSnapshot(recovered)
      assert(recoveredSnap == persistedAfterTurn1)
    }
  }
