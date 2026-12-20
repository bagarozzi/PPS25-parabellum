package it.unibo.parabellum
package protocol

/**
 * The rule that the name of a match has to follow. It is shared by the clients and the server,
 * because the name ends up in the address of the match, in the name of its entity and in the name of its topic.
 */
object MatchIds:

  /** The rule, ready to be shown to the user. */
  val Rule: String = "a match name has from 1 to 64 letters, digits, - or _"

  def isValid(matchId: String): Boolean = matchId.matches("[A-Za-z0-9_-]{1,64}")
