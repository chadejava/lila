package lila.core

/* chessmen: M-291, Study on Play: who may read a study, and who may chat in it.
 *
 * - Public studies belong to chess.men: only an admin makes one public; its author is shown as "chess.men".
 * - A coach's study is read only by the coach, the coach's assistant coaches, the coach's own students and admins.
 * - Anyone else's study stays private to its owner. Nobody but an admin can make a study public or unlisted.
 * - Chat only in a coach's study, for the coach, assistant coaches and students; never in a public study.
 *
 * The coach-student relation lives only in SSCH. lila asks the chess.men site (lila.web.ChessmenStudyAccess, set at
 * startup with setFetch) and keeps each answer in memory for a short time. No answer (site slow or down) means
 * `none`: no coach, no student, no admin, so a coach's study is never shown on a failure. */
object chessmenStudy:

  case class Access(
      admin: Boolean,
      coach: Boolean, // an approved coach (their own studies are coach studies)
      coaches: Set[String], // the active coach of a student (numbers)
      assists: Set[String], // the coaches this person is an assistant coach of
      names: Map[String, String] // display names of those coaches
  ):
    def under(owner: String): Boolean = coaches(owner) || assists(owner)
    def coachNumbers: Set[String] = coaches ++ assists

  val none = Access(false, false, Set.empty, Set.empty, Map.empty)

  @volatile private var fetch: String => Fu[Access] = _ => scala.concurrent.Future.successful(none)
  def setFetch(f: String => Fu[Access]): Unit = fetch = f
  def of(userId: String): Fu[Access] = fetch(userId)

  // the feature flag (config chessmen.study.enabled, set by lila.web.Chessmen.load): off = all of this is inactive
  // and Study stays as before (hidden, coaching lessons through the signed server API only)
  @volatile private var enabledOn = false
  def setEnabled(value: Boolean): Unit = enabledOn = value
  def enabled: Boolean = enabledOn && chessmen.anonymous

  // one setting switches all study chat off (config chessmen.study.chat, default on)
  @volatile private var chatOn = true
  def setChat(value: Boolean): Unit = chatOn = value
  def chat: Boolean = chatOn

  // M-294: the chess.men site (lila.web.Chessmen.load), for the "Play it out" link of a chapter; None = no link
  @volatile var siteUrl: Option[String] = None

  // the author of every public study
  val publicAuthor = "chess\u00b7men" // M-293: the name on screen has a middle dot
