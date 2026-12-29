package lila.study

import lila.core.chessmenStudy
import lila.core.study.Visibility

/* chessmen: M-291, the access rules of Study on Play (see lila.core.chessmenStudy for the decisions).
 * Every check here is on the server: the form, the socket, the API, clone, export and embed all pass through it. */
object ChessmenStudyRules:

  // small map/flatMap steps only
  private given Executor = scala.concurrent.ExecutionContext.parasitic

  def access(userId: Option[UserId]): Fu[chessmenStudy.Access] =
    userId.fold(fuccess(chessmenStudy.none))(u => chessmenStudy.of(u.value))

  /* read the study: a public study (only an admin makes one), its owner and members, an admin, or someone under
   * the owner as a student or an assistant coach. M-295: a coach's study "for my students" is stored as unlisted;
   * a private study is read only by its owner, its members and admins */
  def canRead(study: Study, userId: Option[UserId]): Fu[Boolean] =
    if study.isPublic then fuccess(true)
    else
      userId match
        case None => fuccess(false)
        case Some(u) if study.isMember(u) => fuccess(true)
        case Some(u) => access(u.some).map(a => a.admin || (study.isUnlisted && a.under(study.ownerId.value)))

  /* true when the reader gets in only through the coach relation (not owner or member): lila-ws then needs a grant */
  def readsAsStudent(study: Study, userId: UserId): Fu[Boolean] =
    if study.isPublic || study.isMember(userId) then fuccess(false)
    else access(userId.some).map(a => (study.isUnlisted && a.under(study.ownerId.value)) || a.admin)

  /* the chat of a coach's study: the coach, the coach's assistant coaches and students; never a public study */
  def canChat(study: Study, userId: UserId): Fu[Boolean] =
    if !chessmenStudy.chat || study.isPublic then fuccess(false)
    else
      access(userId.some).flatMap: a =>
        if study.isOwner(userId) then fuccess(a.coach)
        else if study.isUnlisted && a.under(study.ownerId.value) then fuccess(true)
        else fuccess(false)

  /* chessmen M-294: who may delete a single chat line: the coach (owner), an assistant of that coach, an admin */
  def canDeleteChatLine(study: Study, userId: UserId): Fu[Boolean] =
    if !chessmenStudy.enabled || study.isPublic then fuccess(false)
    else
      access(userId.some).map: a =>
        a.admin || (study.isOwner(userId) && a.coach) || a.assists.contains(study.ownerId.value)

  /* whether a study shows a chat at all (the owner's coach status decides): for the page and the socket */
  def isCoachStudy(study: Study): Fu[Boolean] =
    if study.isPublic then fuccess(false)
    else access(study.ownerId.some).map(_.coach)

  /* only an admin makes a study public or unlisted; for everyone else it stays private, cannot be cloned or
   * exported by anyone but the owner (a student cannot pass a coach's study on), and the chat is decided by
   * canChat above (the setting is "everyone": the room itself is limited to the people who may read) */
  def clamp(study: Study, a: chessmenStudy.Access): Study =
    // M-295: an admin: public or private; a coach: for my students (stored as unlisted) or private; others: private
    val visibility = study.visibility match
      case Visibility.public if a.admin => Visibility.public
      case Visibility.public | Visibility.unlisted if a.coach => Visibility.unlisted
      case _ => Visibility.`private`
    if a.admin then study.copy(visibility = visibility)
    else
      study.copy(
        visibility = visibility,
        settings = study.settings.copy(
          cloneable = Settings.UserSelection.Owner,
          shareable = Settings.UserSelection.Owner,
          chat = Settings.UserSelection.Everyone
        )
      )

  def clampFor(userId: UserId): Fu[Study => Study] =
    access(userId.some).map(a => clamp(_, a))

  /* M-295: the visibility choices of the study form, for this person (the server clamps anyway) */
  def visibilityChoices(userId: Option[UserId]): Fu[List[String]] =
    access(userId).map: a =>
      (a.admin.option("public") ++ a.coach.option("unlisted")).toList :+ "private"

  /* display names inside a study: never a member number. Public study: the author is "chess.men". A coach's study:
   * the coach's name (from the chess.men site) and a random name per study for everyone else. */
  def names(study: Study, viewer: Option[UserId], userIds: Iterable[UserId]): Fu[Map[UserId, String]] =
    def random(u: UserId) = lila.core.chessmen.alias(s"study:${study.id}:$u", white = true)
    if study.isPublic then
      fuccess(userIds.map(u => u -> (if study.isOwner(u) then chessmenStudy.publicAuthor else random(u))).toMap)
    else
      // the site sends the names of the viewer's coaches, and a coach's own name to the coach
      access(viewer).map: a =>
        userIds
          .map: u =>
            u -> (if study.isOwner(u) then a.names.getOrElse(u.value, random(u)) else random(u))
          .toMap

  // asked as that user: a coach gets the own name from the site, anyone else a random name
  def displayName(study: Study, userId: UserId): Fu[String] =
    names(study, userId.some, List(userId)).map(_.getOrElse(userId, "?"))

  /* a reader (not a contributor) never gets a member number in the comments: each comment author becomes
   * the display name ("chess.men", the coach's name or a random name) */
  def readerChapter(study: Study, chapter: Chapter, viewer: Option[UserId]): Fu[Chapter] =
    import lila.tree.{ Branches, Node }
    import Node.Comment.Author
    def authors(cs: Node.Comments): List[UserId] = cs.value.collect { case Node.Comment(_, _, Author.User(id, _), _) => id }
    def inTree(bs: Branches): List[UserId] =
      bs.toList.flatMap(b => authors(b.comments) ++ authors(b.startingComments) ++ inTree(b.children))
    if !chessmenStudy.enabled || viewer.exists(study.canContribute) then fuccess(chapter)
    else
      val ids = (authors(chapter.root.comments) ++ inTree(chapter.root.children)).distinct
      if ids.isEmpty then fuccess(chapter)
      else
        names(study, viewer, ids).map: n =>
          def fix(cs: Node.Comments) = Node.Comments(cs.value.map: c =>
            c.by match
              case Author.User(id, _) => c.copy(by = Author.External(n.getOrElse(id, chessmenStudy.publicAuthor)))
              case _ => c)
          chapter.copy(root =
            chapter.root.copy(
              comments = fix(chapter.root.comments),
              children = chapter.root.children.updateAllWith(b =>
                b.copy(comments = fix(b.comments), startingComments = fix(b.startingComments))
              )
            )
          )
