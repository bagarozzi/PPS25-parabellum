package it.unibo.parabellum
package server

/**
 * Marker for the messages that travel between the nodes of the cluster.
 * They are serialized as CBOR: the binding is in `application.conf`.
 */
trait CborSerializable
