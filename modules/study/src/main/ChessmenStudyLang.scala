package lila.study

import play.api.i18n.Lang

/* chessmen M-305/M-308: the language of a study (lila has no such field). Stored as "lang" ("en", "id").
 * The public lists (All studies, Topics, Search) show only the studies in the page language: an Indonesian page the
 * Indonesian studies, any other page the English ones; a public study without a language counts as English.
 * No choice on the page. "My studies", a coach's studies for the students and a direct link are not filtered. */
object ChessmenStudyLang:

  // add a language here (code, name in its own language)
  val all: List[(String, String)] = List("en" -> "English", "id" -> "Bahasa Indonesia")
  val codes: List[String] = all.map(_._1)
  val default = "en"
  val pgnTag = "Language"

  def valid(code: String): Option[String] = Some(code.trim.toLowerCase).filter(codes.contains)

  /* the page language as a study language: the default for a new study and the filter of the public lists */
  def ofLang(lang: Lang): String = valid(lang.language) | default

  /* [Language "id"] in a PGN being imported (lila drops unknown tags, so it is read from the text) */
  private val tagRegex = """(?m)^\[Language\s+"([A-Za-z-]{2,10})"\]""".r
  def fromPgn(pgn: String): Option[String] = tagRegex.findFirstMatchIn(pgn).flatMap(m => valid(m.group(1)))
