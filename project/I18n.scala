import java.io.{ File, FileOutputStream, ObjectOutputStream }
import java.util.{ HashMap, ArrayList }
import sbt.*
import scala.jdk.CollectionConverters.*

object I18n:
  def serialize(
      sourceDir: File,
      destDir: File,
      dbs: List[String],
      outputDir: File
  ): Seq[File] =
    val locales = "en-GB" :: (destDir / "site").listFiles.map(_.getName.takeWhile(_ != '.')).sorted.toList

    outputDir.mkdirs()

    val files = locales.map { locale =>
      val file = new File(outputDir, s"i18n.$locale.ser")
      val translations = makeMap(locale, sourceDir, destDir, dbs.asJava)
      val out = new ObjectOutputStream(new FileOutputStream(file))
      out.writeObject(translations)
      out.close()
      file
    }
    files

  private def makeMap(
      locale: String,
      sourceDir: File,
      destDir: File,
      dbs: java.util.List[String]
  ) =
    val result = new HashMap[String, Object]()
    dbs.forEach { db =>
      val file =
        if locale == "en-GB" then new File(sourceDir, s"$db.xml")
        else new File(destDir, s"$db/$locale.xml")
      if file.exists && file.isFile then
        val xml = scala.xml.XML.loadFile(file)
        xml.child.foreach { e =>
          val key = toKey(e, db)
          e.label match
            case "string" =>
              result.put(key, unescapeQuotes(e.text))
            case "plurals" =>
              val plurals = new HashMap[String, String]()
              e.child.filter(_.label == "item").foreach { i =>
                plurals.put(i.\("@quantity").toString, unescapeQuotes(i.text))
              }
              result.put(key, plurals)
            case _ =>
        }
    }
    // chessmen: our terminology (chessmen/i18n-<language>.json, e.g. i18n-en.json, i18n-id.json) replaces
    // the upstream wording of that language. English only changes keys it has; other languages get the
    // term even where the upstream translation is missing (it would otherwise fall back to English).
    val language = locale.takeWhile(_ != '-')
    terms(language).foreach: (k, v) =>
      if language != "en" || result.containsKey(k) then result.put(k, v)
    result

  // chessmen: "key": "value" pairs of chessmen/i18n-<language>.json (flat object of strings, keys starting with _ ignored)
  private val termsCache = new java.util.concurrent.ConcurrentHashMap[String, List[(String, String)]]()
  private def terms(language: String): List[(String, String)] =
    termsCache.computeIfAbsent(
      language,
      _ =>
        val f = new File(s"chessmen/i18n-$language.json")
        if !f.isFile then Nil
        else
          """"([^"_][^"]*)"\s*:\s*"((?:[^"\\]|\\.)*)"""".r
            .findAllMatchIn(IO.read(f))
            .map(m => m.group(1) -> m.group(2).replace("\\\"", "\"").replace("\\\\", "\\"))
            .toList
    )

  private def unescapeQuotes(s: String) =
    rebrand(s.replace("\\\"", "\"").replace("\\'", "'"))

  // chessmen: show our site name (chessmen/brand.txt) instead of Lichess / lichess.org in every language.
  // Word forms with endings (e.g. "Lichessin") are replaced whole.
  private lazy val brandName =
    val f = new File("chessmen/brand.txt")
    if f.isFile then IO.read(f).trim else "Lichess"
  private val brandRegex = """(?<!\p{L})(?:[Ll]ichess|LICHESS)(?:\.org)?\p{javaLowerCase}*""".r
  // chessmen M-293: the name in a sentence is written with a middle dot (chess\u00b7men); "lichess.org" is an
  // address there and keeps the period
  private lazy val brandText = brandName.replace(".", "\u00b7")
  private def rebrand(s: String) =
    brandRegex.replaceAllIn(
      s,
      m => java.util.regex.Matcher.quoteReplacement(if m.matched.contains(".org") then brandName else brandText)
    )

  private def toKey(e: scala.xml.Node, db: String) =
    if db == "site" then e.\("@name").toString
    else s"$db:${e.\("@name")}"
