package lila.study

import play.api.i18n.Lang
import play.api.mvc.RequestHeader

/* chessmen M-305: the language of a study (lila has no such field). Stored as "lang" ("en", "id"); a study
 * without one shows in every language choice. The lists All studies, Topics and Search show the reader's choice:
 * ?show=en|id|all (kept in a cookie), else the reader's site language. A link to a study always opens. */
object ChessmenStudyLang:

  // add a language here (code, name in its own language)
  val all: List[(String, String)] = List("en" -> "English", "id" -> "Bahasa Indonesia")
  val codes: List[String] = all.map(_._1)
  val cookieName = "cm_study_lang"
  val pgnTag = "Language"

  def valid(code: String): Option[String] = Some(code.trim.toLowerCase).filter(codes.contains)

  /* the default language of a new study: the person's site language when we have it, else English */
  def ofLang(lang: Lang): String = valid(lang.language) | "en"

  private def validChoice(s: String) = if s == "all" then Some(s) else valid(s)

  /* "en", "id" or "all" */
  def choice(req: RequestHeader, lang: Lang): String =
    req
      .getQueryString("show")
      .flatMap(validChoice)
      .orElse(req.cookies.get(cookieName).map(_.value).flatMap(validChoice))
      .getOrElse(ofLang(lang))

  /* the list filter: None = all */
  def filter(choice: String): Option[String] = valid(choice)

  /* a choice made now (?show=), to keep in the cookie */
  def chosenNow(req: RequestHeader): Option[String] = req.getQueryString("show").flatMap(validChoice)

  /* [Language "id"] in a PGN being imported (lila drops unknown tags, so it is read from the text) */
  private val tagRegex = """(?m)^\[Language\s+"([A-Za-z-]{2,10})"\]""".r
  def fromPgn(pgn: String): Option[String] = tagRegex.findFirstMatchIn(pgn).flatMap(m => valid(m.group(1)))
