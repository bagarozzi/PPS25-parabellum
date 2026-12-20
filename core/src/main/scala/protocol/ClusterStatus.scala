package it.unibo.parabellum
package protocol

import snapshot.GameSnapshot
import upickle.default.ReadWriter

/**
 * Membership and reachability view of the cluster node answering `GET /cluster/status`.
 */
case class ClusterStatusSnapshot(
    selfAddress: String,
    selfStatus: String,
    leader: Option[String],
    upMembers: Seq[String],
    unreachable: Seq[String]
) derives ReadWriter

/**
 * Hosting node and current board state of a sharded match answering `GET /matches/{id}`.
 */
case class MatchStatusSnapshot(
    matchId: String,
    hostNode: String,
    started: Boolean,
    snapshot: Option[GameSnapshot]
) derives ReadWriter
