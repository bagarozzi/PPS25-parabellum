package it.unibo.parabellum
package server

import com.typesafe.config.{Config, ConfigFactory, ConfigValueFactory}
import org.apache.pekko.actor.{ActorSystem as ClassicActorSystem}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.persistence.jdbc.testkit.scaladsl.SchemaUtils
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * Server entry point.
 *  - Local dev (default): boots nodes on ports 2551, 2552 (or CLI args) with HTTP gateways on 8080, 8081, ...
 *  - Container mode (`CLUSTER_PORT` set or `--single`): boots one node in its own JVM and exits on SBR downing.
 */
object ServerMain:

  val SystemName: String = "ParabellumCluster"
  private val DefaultPorts = Seq(2551, 2552)
  private val FirstHttpPort = 8080

  def main(args: Array[String]): Unit =
    val singleNode = sys.env.contains("CLUSTER_PORT") || args.contains("--single")
    val base = withSeedNodesFromEnv(ConfigFactory.load())
    if base.getBoolean("parabellum.persistence.create-schema") then createSchemaWithRetry(base, attemptsLeft = 6)

    if singleNode then
      val config = ConfigFactory.parseString("pekko.coordinated-shutdown.exit-jvm = on").withFallback(base)
      ActorSystem(ClusterNode(Some(config.getInt("parabellum.http.port"))), SystemName, config)
    else
      val portArgs = args.filterNot(_.startsWith("--"))
      val ports = if portArgs.isEmpty then DefaultPorts else portArgs.toSeq.map(_.toInt)
      ports.foreach: port =>
        val config = ConfigFactory.parseString(s"pekko.remote.artery.canonical.port = $port").withFallback(base)
        val httpPort = FirstHttpPort + (port - DefaultPorts.head)
        ActorSystem(ClusterNode(Some(httpPort)), SystemName, config)

  /** Overrides `pekko.cluster.seed-nodes` when `CLUSTER_SEEDS` (comma-separated) is provided. */
  def withSeedNodesFromEnv(base: Config, seedsEnv: Option[String] = sys.env.get("CLUSTER_SEEDS")): Config =
    val seeds = seedsEnv.toSeq.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)
    if seeds.isEmpty then base
    else base.withValue("pekko.cluster.seed-nodes", ConfigValueFactory.fromIterable(seeds.asJava))

  private def createSchemaWithRetry(config: Config, attemptsLeft: Int): Unit =
    try
      given system: ClassicActorSystem =
        ClassicActorSystem("schema-setup", ConfigFactory.parseString("pekko.actor.provider = local").withFallback(config))
      try Await.result(SchemaUtils.createIfNotExists(), 30.seconds)
      finally system.terminate()
    catch
      case NonFatal(error) if attemptsLeft > 1 =>
        System.err.println(s"Database schema setup not ready (${error.getMessage}), retrying in 2s...")
        Thread.sleep(2000)
        createSchemaWithRetry(config, attemptsLeft - 1)
