package lila.study

import lila.db.AsyncColl
import lila.db.dsl.{ *, given }

/* chessmen: M-291. lila-ws lets a socket into a private study only for its members (it reads the study in MongoDB).
 * A coach's student or assistant coach is not a member: lila asks the chess.men site on each page load and, when
 * the answer is yes, writes a short grant here; lila-ws accepts a grant that has not run out (lila-ws Mongo.scala).
 * The grant is not a copy of the coach-student relation: it runs out after a few minutes and is renewed only by
 * a new yes from the site, so a student who left the coach cannot open the study again. One row per study and
 * person (upserted). */
final class ChessmenStudySocketGrant(coll: AsyncColl)(using Executor):

  private val minutes = 20

  def give(studyId: StudyId, userId: UserId): Funit =
    coll:
      _.update
        .one(
          $id(s"$studyId:$userId"),
          $doc("s" -> studyId, "u" -> userId, "until" -> nowInstant.plusMinutes(minutes)),
          upsert = true
        )
        .void

  def removeStudy(studyId: StudyId): Funit = coll(_.delete.one($doc("s" -> studyId)).void)
