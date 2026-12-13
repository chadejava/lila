package lila.study

import reactivemongo.api.bson.*

import lila.db.AsyncColl
import lila.db.dsl.{ *, given }

/* chessmen: display names for coaching studies (docs/COACHING_DESIGN.md §4.4).
 * Chess Stream sends a name with each grant (the coach's professional name, the student's name). They are kept
 * here per study and member, shown only inside that study, and deleted with the member or the study.
 * They are not lila account names: profiles, games and the anonymous aliases never see them. */
final class ChessmenStudyNames(coll: AsyncColl)(using Executor):

  private def id(studyId: StudyId, userId: UserId) = s"$studyId:$userId"

  def set(studyId: StudyId, userId: UserId, name: String): Funit =
    coll:
      _.update
        .one(
          bid(id(studyId, userId)),
          bdoc("s" -> studyId, "u" -> userId, "n" -> name.trim.take(60)),
          upsert = true
        )
        .void

  def remove(studyId: StudyId, userId: UserId): Funit =
    coll(_.delete.one(bid(id(studyId, userId))).void)

  def removeStudy(studyId: StudyId): Funit =
    coll(_.delete.one(bdoc("s" -> studyId)).void)

  /* userId -> display name, for one study */
  def of(studyId: StudyId): Fu[Map[UserId, String]] =
    coll:
      _.find(bdoc("s" -> studyId), bdoc("u" -> true, "n" -> true, "_id" -> false).some)
        .cursor[Bdoc]()
        .listAll()
        .map:
          _.flatMap(d => (d.getAsOpt[UserId]("u"), d.string("n")).mapN(_ -> _)).toMap

object ChessmenStudyNames:
  val clean: String => Option[String] = s =>
    lila.common.String.fullCleanUp(s).trim.take(60).some.filter(_.nonEmpty)
