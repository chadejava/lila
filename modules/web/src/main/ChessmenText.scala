package lila.web

import play.api.libs.json.{ JsObject, JsString, Json }

import lila.core.i18n.Translate

/* chessmen: texts of our own chess.men screens, in the visitor's language.
 * Files: conf/chessmen-text/<language>.json (on the classpath as chessmen-text/...), flat "key": "text".
 * A key missing in a language falls back to English, then to the key itself. {0}, {1}... are filled in.
 * Lichess's own screens keep using lila's translation system (with our terms, chessmen/i18n-<language>.json). */
object ChessmenText:

  val languages = List("en", "id", "es", "fr", "de")

  private val texts: Map[String, Map[String, String]] =
    languages.flatMap(l => load(l).map(l -> _)).toMap

  private def load(language: String): Option[Map[String, String]] =
    Option(getClass.getClassLoader.getResourceAsStream(s"chessmen-text/$language.json")).flatMap: in =>
      try
        Json
          .parse(in)
          .asOpt[JsObject]
          .map(_.fields.collect { case (k, JsString(v)) if !k.startsWith("_") => k -> v }.toMap)
      catch
        case e: Exception =>
          lila.log("chessmen").warn(s"chessmen-text/$language.json: ${e.getMessage}")
          None
      finally in.close()

  def get(language: String, key: String): String =
    texts.get(language).flatMap(_.get(key)).orElse(texts.get("en").flatMap(_.get(key))).getOrElse(key)

  def apply(key: String, args: Any*)(using t: Translate): String =
    args.zipWithIndex.foldLeft(get(t.lang.language, key)):
      case (text, (arg, i)) => text.replace(s"{$i}", arg.toString)

  def has(key: String): Boolean = texts.get("en").exists(_.contains(key))

  /* CM-P050: the few texts that browser code outside our own pages needs (ui/lib/src/chessmenText.ts),
   * sent with every page as <script id="cm-text">: keep this list short */
  def forPage(using Translate): JsObject = forJs("ai.label.", "study.comment.", "study.cm.", "chat.") // chessmen M-294: chat., study.cm.

  /* the texts whose key starts with one of the prefixes, for the browser code (lobby, practice page) */
  def forJs(prefixes: String*)(using t: Translate): JsObject =
    JsObject:
      texts
        .getOrElse("en", Map.empty)
        .keys
        .filter(k => prefixes.exists(k.startsWith))
        .toList
        .sorted
        .map(k => k -> JsString(get(t.lang.language, k)))
