package lila.web

import java.util.concurrent.ConcurrentHashMap

/* chessmen: CM-P037 A3 (lila-fork/docs/reports/CM-P037_A3_REPORT.md). A coach's students-only lesson: the player
 * opened it with chess.men's signed lesson pass (accepted once), so lila remembers, for this player and this lesson,
 * the attempt ticket. While it is remembered, lila asks tbase for the lesson with the grant header (tbase serves a
 * students-only lesson to nobody else) and reports solved chapters to chess.men with the ticket.
 * In memory only, 12 hours: after a restart the student opens the lesson again from chess.men (a new attempt; the
 * chapters already solved stay counted there). lila knows nothing about coaches or assignments. */
object ChessmenLessonGrant:

  private val lifetimeMillis = 12L * 3600 * 1000
  private val grants = ConcurrentHashMap[String, (String, Long)]()

  private def id(userId: String, lessonKey: String) = s"$userId|$lessonKey"

  def add(userId: String, lessonKey: String, ticket: String): Unit =
    val now = nowMillis
    if grants.size > 20000 then grants.entrySet.removeIf(_.getValue._2 < now)
    grants.put(id(userId, lessonKey), ticket -> (now + lifetimeMillis))

  /* the attempt ticket, while the grant lasts */
  def ticket(userId: String, lessonKey: String): Option[String] =
    Option(grants.get(id(userId, lessonKey))).collect:
      case (ticket, until) if until > nowMillis => ticket
