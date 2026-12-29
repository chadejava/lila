package lila.core
package game

import _root_.chess.format.pgn.PgnStr
import _root_.chess.{ ByColor, Centis, Color, Ply }

import lila.core.id.{ SimulId, SwissId, TourId }
import lila.core.userId.UserId

case class GameMetadata(
    source: Option[Source],
    pgnImport: Option[PgnImport],
    tournamentId: Option[TourId],
    swissId: Option[SwissId],
    simulId: Option[SimulId],
    analysed: Boolean,
    drawOffers: GameDrawOffers,
    rules: Set[GameRule],
    title: Option[String] = None // chessmen: M-246, an optional title (ChessmenTitle)
):
  def pgnDate = pgnImport.flatMap(_.date)
  def pgnUser = pgnImport.flatMap(_.user)
  def hasRule(rule: GameRule.type => GameRule) = rules(rule(GameRule))
  def nonEmptyRules = rules.nonEmpty.option(rules)

val emptyDrawOffers = GameDrawOffers(Set.empty, Set.empty)
val emptyMetadata =
  GameMetadata(None, None, None, None, None, analysed = false, emptyDrawOffers, rules = Set.empty)

def newMetadata(source: Source) = emptyMetadata.copy(source = source.some)

/* chessmen: M-246, a game's optional title. The chess.men site sends it when it starts the game; lila only stores it
 * (field "cmt") and shows it (My games, the game page). "@<code>" = one of our own titles, shown in the reader's
 * language (chessmen-text "gametitle.<code>"; an unknown code shows nothing); anything else is free text as typed, at
 * most 60 characters, always escaped. A title never says anything about the opponent. */
object ChessmenTitle:
  val maxLength = 60
  def code(c: String): Option[String] = Option.when(c.matches("[a-z][a-z0-9-]{1,30}"))(s"@$c")
  def text(s: String): Option[String] =
    val clean = s.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").trim.stripPrefix("@").trim.take(maxLength).trim
    Option.when(clean.nonEmpty)(clean)
  def codeOf(title: String): Option[String] = Option.when(title.startsWith("@"))(title.drop(1))
  // chessmen M-296: a game from "Play it out" in a study: "@study:<study id>:<chapter id>"
  private val idRx = "[A-Za-z0-9]{8}"
  def study(studyId: String, chapterId: String): Option[String] =
    Option.when(studyId.matches(idRx) && chapterId.matches(idRx))(s"@study:$studyId:$chapterId")
  def studyOf(title: String): Option[(String, String)] =
    codeOf(title).map(_.split(':')).collect { case Array("study", s, c) => (s, c) }

case class GameDrawOffers(white: Set[Ply], black: Set[Ply]):

  def isEmpty = white.isEmpty && black.isEmpty

  def lastBy(color: Color): Option[Ply] = color.fold(white, black).maxOption(using intOrdering)

  def add(color: Color, ply: Ply) =
    color.fold(copy(white = white.incl(ply)), copy(black = black.incl(ply)))

  def beforePly(ply: Ply): GameDrawOffers =
    copy(white = white.filter(_ < ply), black = black.filter(_ < ply))

  // lichess allows to offer draw on either turn,
  // normalize to pretend it was done on the opponent turn.
  private def normalize(color: Color): Set[Ply] = color
    .fold(white, black)
    .map: ply =>
      if ply.turn == color then ply + 1 else ply

  def normalizedPlies: Set[Ply] = normalize(Color.white) ++ normalize(Color.black)

case class PgnImport(
    user: Option[UserId],
    date: Option[String],
    pgn: PgnStr,
    // hashed PGN for DB unicity
    h: Option[Array[Byte]]
)

type ClockHistory = ByColor[Vector[Centis]]

object ClockHistory:
  val empty: ClockHistory = ByColor.fill(Vector.empty)

  extension (clockHistory: ClockHistory)
    // first state is of the color that moved first.
    def bothClockStates(firstMoveBy: Color): Vector[Centis] =
      interleave(clockHistory(firstMoveBy), clockHistory(!firstMoveBy))
