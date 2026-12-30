package lila.study

import reactivemongo.api.bson.{ BSONNull, BSONString }
import scalalib.paginator.Paginator

import lila.core.i18n.I18nKey
import lila.core.study.StudyOrder
import lila.db.dsl.{ *, given }
import lila.db.paginator.{ Adapter, CachedAdapter }
import lila.memo.SettingStore
import lila.study.ui.StudyFormat

final class StudyPager(
    studyRepo: StudyRepo,
    chapterRepo: ChapterRepo,
    settingStore: SettingStore.Builder
)(using Executor):

  val maxPerPage = MaxPerPage(16)
  val maxPerPageCompact = MaxPerPage(64)
  val defaultNbChaptersPerStudy = 4

  object featured:
    import scalalib.Iso
    import lila.core.data.Strings
    import reactivemongo.api.bson.BSONHandler
    private type Ids = List[StudyId]
    private given Iso[String, Ids] = lila.common.Iso
      .strings("\n")
      .map[Ids](
        s => StudyId.from(s.value.filter(_.nonEmpty).map(_.takeRight(8))),
        s => Strings(StudyId.raw(s))
      )
    private given BSONHandler[Ids] = lila.db.dsl.isoHandler
    private given SettingStore.StringReader[Ids] = SettingStore.StringReader.fromIso
    private given SettingStore.Formable[Ids] = SettingStore.Formable.stringIsoForm
    val setting = settingStore[Ids](
      "studyFeatured",
      text = "Featured studies, one URL per line".some,
      default = Nil
    )

  import BSONHandlers.given
  import studyRepo.{
    selectLiker,
    selectMemberId,
    selectOwnerId,
    selectPrivateOrUnlisted,
    selectPublic,
    selectPublicFeaturable,
    selectUnlisted,
    selectTopic
  }

  /* chessmen M-305: only studies in this language, or without a language (None = every language) */
  // chessmen M-308: a study without a language counts as English
  private def langSelect(lang: Option[String]) =
    lang.so: l =>
      if l == ChessmenStudyLang.default then bdoc("lang" -> bdoc("$in" -> List(BSONString(l), BSONNull)))
      else bdoc("lang" -> l)

  def all(order: StudyOrder, page: Int, lang: Option[String] = None)(using Option[Me], StudyFormat) =
    val showFeatured = (order == StudyOrder.hot || order == StudyOrder.popular) && page == 1
    val featuredIds = showFeatured.so(featured.setting.get())
    paginator(
      accessSelect() ++ langSelect(lang) ++ featuredIds.nonEmptyOption.so(ids => bdoc("_id".nin(ids))),
      order,
      page,
      fuccess(9999).some
    ).flatMap: pager =>
      if featuredIds.nonEmpty then
        for
          studies <- studyRepo.byOrderedIds(featuredIds)
          extra <- withChaptersAndLiking()(studies)
        yield pager.withCurrentPageResults(extra ++ pager.currentPageResults)
      else fuccess(pager)

  def byOwner(owner: User, order: StudyOrder, page: Int)(using Option[Me], StudyFormat) =
    paginator(
      selectOwnerId(owner.id) ++ accessSelect(trash = true),
      order,
      page
    )

  def mine(order: StudyOrder, page: Int)(using me: Me)(using StudyFormat) =
    paginator(
      selectOwnerId(me),
      order,
      page
    )

  def minePublic(order: StudyOrder, page: Int)(using me: Me)(using StudyFormat) =
    paginator(
      selectOwnerId(me) ++ selectPublic,
      order,
      page
    )

  def minePrivate(order: StudyOrder, page: Int)(using me: Me)(using StudyFormat) =
    paginator(
      selectOwnerId(me) ++ selectPrivateOrUnlisted,
      order,
      page
    )

  def mineMember(order: StudyOrder, page: Int)(using me: Me)(using StudyFormat) =
    paginator(
      selectMemberId(me) ++ bdoc("ownerId".neq(me.userId)),
      order,
      page
    )

  /* chessmen M-291: search without the search service: study names, among what the reader may open (public
   * studies and their own). The coach's studies are found on "From my coach". */
  def chessmenSearch(text: String, order: StudyOrder, page: Int, lang: Option[String] = None)(using
      Option[Me],
      StudyFormat
  ) =
    paginator(
      bdoc("name" -> bdoc("$regex" -> java.util.regex.Pattern.quote(text), "$options" -> "i")) ++
        accessSelect(trash = true) ++ langSelect(lang),
      order,
      page
    )

  /* chessmen M-291: the studies of these owners (my coach, the coaches I assist), as the chess.men site answered */
  def fromCoach(owners: Set[UserId], order: StudyOrder, page: Int)(using me: Me)(using StudyFormat) =
    paginator(
      // M-295: only the studies "for my students" (stored as unlisted), never a coach's private ones
      bdoc("ownerId" -> bdoc("$in" -> owners.toList.map(_.value), "$ne" -> me.userId.value)) ++ selectUnlisted,
      order,
      page
    )

  def mineLikes(order: StudyOrder, page: Int)(using me: Me)(using StudyFormat) =
    paginator(
      selectLiker(me) ++ accessSelect(unlisted = true, trash = true) ++ bdoc("ownerId".neq(me.userId)),
      order,
      page
    )

  def byTopic(topic: StudyTopic, order: StudyOrder, page: Int, lang: Option[String] = None)(using
      me: Option[Me]
  )(using StudyFormat) =
    val onlyMine = me.ifTrue(order == StudyOrder.mine && !lila.core.chessmenStudy.enabled) // chessmen M-295
    paginator(
      selectTopic(topic) ++ onlyMine.fold(accessSelect())(selectMemberId(_)) ++ langSelect(lang),
      order,
      page,
      hint = onlyMine.isDefined.option(bdoc("uids" -> 1, "rank" -> -1))
    )

  private def accessSelect(unlisted: Boolean = false, trash: Boolean = false)(using
      me: Option[Me]
  ) =
    val public = if trash then selectPublic else selectPublicFeaturable
    // chessmen M-295: every list but "My studies" and "From my coach" shows chess.men's public studies only
    if lila.core.chessmenStudy.enabled then public
    else
      me.fold(public): u =>
        if unlisted then or(public, selectMemberId(u), selectUnlisted)
        else or(public, selectMemberId(u))

  private def paginator(
      selector: Bdoc,
      order: StudyOrder,
      page: Int,
      nbResults: Option[Fu[Int]] = none,
      hint: Option[Bdoc] = none
  )(using Option[Me])(using format: StudyFormat): Fu[Paginator[Study.WithChaptersAndLiked]] =
    studyRepo.coll: coll =>
      val adapter = Adapter[Study](
        collection = coll,
        selector = selector ++ selector.contains("topics").not.so(bdoc("topics".neq("Broadcast"))),
        projection = studyRepo.projection.some,
        sort = order match
          case StudyOrder.hot => sort.desc("rank")
          case StudyOrder.newest => sort.desc("createdAt")
          case StudyOrder.oldest => sort.asc("createdAt")
          case StudyOrder.updated => sort.desc("updatedAt")
          case StudyOrder.popular => sort.desc("likes")
          case StudyOrder.alphabetical => sort.asc("name")
          // mine filter for topic view
          case StudyOrder.mine => sort.desc("rank")
          // relevant not used here
          case StudyOrder.relevant => sort.desc("rank")
        ,
        hint = hint
      ).mapFutureList(withChaptersAndLiking())
      Paginator(
        adapter = nbResults.fold(adapter)(CachedAdapter(adapter, _)),
        currentPage = page,
        maxPerPage = if format.compact then maxPerPageCompact else maxPerPage
      )

  def withChaptersAndLiking(
      nbChaptersPerStudy: Int = defaultNbChaptersPerStudy
  )(
      studies: Seq[Study]
  )(using format: StudyFormat, me: Option[Me]): Fu[Seq[Study.WithChaptersAndLiked]] =
    if format.compact
    then fuccess(studies.map(Study.WithChaptersAndLiked(_, Seq.empty, false)))
    else if format == StudyFormat.mobile
    then withLiking(studies.map(Study.WithChapters(_, Nil)))
    else withChapters(studies, nbChaptersPerStudy).flatMap(withLiking)

  private def withChapters(
      studies: Seq[Study],
      nbChaptersPerStudy: Int
  ): Fu[Seq[Study.WithChapters]] =
    for chapters <- chapterRepo.idNamesByStudyIds(studies.map(_.id), nbChaptersPerStudy)
    yield studies.map: study =>
      Study.WithChapters(study, chapters.get(study.id).so(_.map(_.name)))

  private def withLiking(
      studies: Seq[Study.WithChapters]
  )(using me: Option[Me]): Fu[Seq[Study.WithChaptersAndLiked]] =
    me.so: u =>
      studyRepo.filterLiked(u, studies.map(_.study.id))
    .map: liked =>
        studies.map { case Study.WithChapters(study, chapters) =>
          Study.WithChaptersAndLiked(study, chapters, liked(study.id))
        }

object Orders:
  import lila.core.study.StudyOrder
  val default = StudyOrder.hot
  val list = StudyOrder.all.filter(_ != StudyOrder.relevant)
  val withoutMine = list.filterNot(_ == StudyOrder.mine)
  val withoutSelector = withoutMine.filter(o => o != StudyOrder.oldest && o != StudyOrder.alphabetical)
  val search =
    List(StudyOrder.hot, StudyOrder.newest, StudyOrder.popular, StudyOrder.alphabetical, StudyOrder.relevant)
  private val byKey = list.mapBy(_.toString)
  def apply(key: String): StudyOrder = byKey.getOrElse(key, default)
  val name: StudyOrder => I18nKey =
    case StudyOrder.hot => I18nKey.study.hot
    case StudyOrder.newest => I18nKey.study.dateAddedNewest
    case StudyOrder.oldest => I18nKey.study.dateAddedOldest
    case StudyOrder.updated => I18nKey.study.recentlyUpdated
    case StudyOrder.popular => I18nKey.study.mostPopular
    case StudyOrder.alphabetical => I18nKey.study.alphabetical
    case StudyOrder.mine => I18nKey.study.myStudies
    case StudyOrder.relevant => I18nKey.study.relevant
