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
 * Entry point of the server.
 *
 * Supports two execution modes:
 *  - **Local development mode** (default when `CLUSTER_PORT` is not set): runs multiple cluster nodes
 *    inside a single JVM (ports `2551, 2552` by default, or the ports passed on the command line),
 *    opening HTTP gateways on `8080, 8081, ...`.
 *  - **Container / single-node mode** (when `CLUSTER_PORT` is set or `--single` is passed): runs one
 *    cluster node in its own JVM, reading `CLUSTER_HOST`, `CLUSTER_PORT`, `CLUSTER_SEEDS`, and `HTTP_PORT`
 *    from environment variables, and exiting the JVM if downed by the Split-Brain Resolver.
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
      startSingleNode(base)
    else
      val portArgs = args.filterNot(_.startsWith("--"))
      val ports = if portArgs.isEmpty then DefaultPorts else portArgs.toSeq.map(_.toInt)
      ports.foreach(port => startLocalNode(port, base))

  /** Overrides `pekko.cluster.seed-nodes` when `CLUSTER_SEEDS` (comma-separated) is provided. */
  def withSeedNodesFromEnv(base: Config, seedsEnv: Option[String] = sys.env.get("CLUSTER_SEEDS")): Config =
    val seeds = seedsEnv.toSeq.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)
    if seeds.isEmpty then base
    else base.withValue("pekko.cluster.seed-nodes", ConfigValueFactory.fromIterable(seeds.asJava))

  /**
   * Creates the tables of the journal and snapshot store if they do not exist, retrying briefly
   * while a containerized database finishes starting up.
   */
  private def createSchemaWithRetry(config: Config, attemptsLeft: Int): Unit =
    try createSchema(config)
    catch
      case NonFatal(error) if attemptsLeft > 1 =>
        System.err.println(s"Database schema setup not ready (${error.getMessage}), retrying in 2s...")
        Thread.sleep(2000)
        createSchemaWithRetry(config, attemptsLeft - 1)

  private def createSchema(config: Config): Unit =
    given system: ClassicActorSystem =
      ClassicActorSystem("schema-setup", ConfigFactory.parseString("pekko.actor.provider = local").withFallback(config))
    try Await.result(SchemaUtils.createIfNotExists(), 30.seconds)
    finally system.terminate()

  private def startSingleNode(base: Config): ActorSystem[ClusterNode.Command] =
    val config = ConfigFactory
      .parseString("pekko.coordinated-shutdown.exit-jvm = on")
      .withFallback(base)
    val clusterPort = config.getInt("pekko.remote.artery.canonical.port")
    val httpPort = config.getInt("parabellum.http.port")
    val runSmoke = config.getBoolean("parabellum.cluster.smoke-test") && clusterPort == DefaultPorts.head
    val smokeTestAfter = Option.when(runSmoke)(15.seconds)
    ActorSystem(ClusterNode(smokeTestAfter, Some(httpPort)), SystemName, config)

  private def startLocalNode(port: Int, base: Config): ActorSystem[ClusterNode.Command] =
    val config = ConfigFactory
      .parseString(s"pekko.remote.artery.canonical.port = $port")
      .withFallback(base)
    val runSmoke = config.getBoolean("parabellum.cluster.smoke-test") && port == DefaultPorts.head
    val smokeTestAfter = Option.when(runSmoke)(15.seconds)
    val httpPort = FirstHttpPort + (port - DefaultPorts.head)
    ActorSystem(ClusterNode(smokeTestAfter, Some(httpPort)), SystemName, config)
