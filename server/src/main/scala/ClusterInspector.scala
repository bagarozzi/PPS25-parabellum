package it.unibo.parabellum
package server

import protocol.ClusterStatusSnapshot
import org.apache.pekko.cluster.MemberStatus
import org.apache.pekko.cluster.typed.Cluster

/** Exposes cluster membership health and reachability to the HTTP gateway. */
trait ClusterInspector:
  def isHealthy: Boolean
  def status(): ClusterStatusSnapshot

object ClusterInspector:

  /** Stub inspector for single-node local route unit tests where no cluster is running. */
  val Local: ClusterInspector = new ClusterInspector:
    override def isHealthy: Boolean = true
    override def status(): ClusterStatusSnapshot =
      ClusterStatusSnapshot(
        selfAddress = "local",
        selfStatus = "Up",
        leader = Some("local"),
        upMembers = Seq("local"),
        unreachable = Seq.empty
      )

  /** Live inspector backed by the node's Pekko [[Cluster]] extension. */
  def from(cluster: Cluster): ClusterInspector = new ClusterInspector:
    override def isHealthy: Boolean =
      val st = cluster.selfMember.status
      st == MemberStatus.Up || st == MemberStatus.WeaklyUp

    override def status(): ClusterStatusSnapshot =
      val state = cluster.state
      val self = cluster.selfMember
      val unreachableSet = state.unreachable
      val up = state.members.toSeq
        .filter(m => (m.status == MemberStatus.Up || m.status == MemberStatus.WeaklyUp) && !unreachableSet.contains(m))
        .map(_.address.toString)
        .sorted
      val unreachable = unreachableSet.toSeq.map(_.address.toString).sorted
      ClusterStatusSnapshot(
        selfAddress = self.address.toString,
        selfStatus = self.status.toString,
        leader = state.leader.map(_.toString),
        upMembers = up,
        unreachable = unreachable
      )
