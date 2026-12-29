package views.study

import chess.format.pgn.PgnStr
import play.api.libs.json.Json

import lila.app.UiEnv.{ *, given }
import lila.common.Json.given

lazy val bits = lila.study.ui.StudyBits(helpers)
lazy val ui = lila.study.ui.StudyUi(helpers)(analyseEndpoints)
lazy val list = lila.study.ui.StudyListUi(helpers, bits)

// chessmen M-291: `writeable` decided by the chessmen rules when given
def chatJson(
    s: lila.study.Study,
    c: lila.chat.UserChat.Mine,
    writeable: Option[Boolean] = None,
    cmDelete: Option[Boolean] = None // chessmen M-294: Some(may delete single lines) when Study on Play decides
)(using
    ctx: Context
) =
  val js = views.chat.json(
    c.chat,
    c.lines,
    name = trans.site.chatRoom.txt(),
    timeout = c.timeout,
    writeable = writeable.getOrElse(ctx.userId.exists(s.canChat)),
    public = true,
    resource = lila.core.chat.PublicSource.Study(s.id),
    // chessmen M-294: lila's own moderation works with account names, which a study chat no longer shows
    localMod = cmDelete.isEmpty && ctx.userId.exists(s.canContribute)
  )
  cmDelete.fold(js)(d => js.deepMerge(Json.obj("data" -> Json.obj("cmDelete" -> d))))

def embed(s: lila.study.Study, chapterId: StudyChapterId, pgn: PgnStr)(using ctx: EmbedContext) =
  val canGetPgn = s.settings.shareable == lila.study.Settings.UserSelection.Everyone
  val isGamebook = pgn.value.contains("""[ChapterMode "gamebook"]""")
  views.analyse.embed.lpv(
    pgn,
    canGetPgn,
    title = s.name.value,
    isGamebook.so:
      Json.obj("gamebook" -> Json.obj("url" -> routes.Study.chapter(s.id, chapterId).url))
  )

def embedNotFound(using EmbedContext) =
  views.base.embed
    .minimal(title = s"404 - ${trans.study.studyNotFound.txt()}", cssKeys = List("bits.lpv.embed")):
      div(cls := "not-found")(h1(trans.study.studyNotFound()))
