package lila.ui

import scalatags.text.Builder

import lila.core.config.NetDomain
import lila.ui.ScalatagsTemplate.{ *, given }

object HtmlHelper:

  // chessmen: plain ring instead of the Lichess horse-head outline (see ui/lib/src/view/controls.ts)
  val spinner: Frag = raw:
    """<div class="spinner"><svg viewBox="-2 -2 54 54"><g mask="url(#spinner-mask)" fill="none"><path id="a" stroke-width="4" d="M25 3A22 22 0 0 1 45.339 16.614"/><path id="b" stroke-width="4" d="M45.339 16.614A22 22 0 0 1 35.198 44.494"/><path id="c" stroke-width="4" d="M35.198 44.494A22 22 0 1 1 25 3"/></g></svg></div>"""

  def qrcode(url: Url, width: Int = 320): Tag =
    canvas(cls := "qrcode", attr("data-qr-url") := url, attr("data-width") := width)

  def titleOrText(v: String)(using ctx: Context): Modifier = titleOrTextFor(ctx.blind, v)

  def titleOrTextFor(blind: Boolean, v: String): Modifier = (t: Builder) =>
    if blind then t.addChild(StringFrag(v))
    else t.setAttr("title", Builder.GenericAttrValueSource(v))

  def copyMeLink(url: Url, name: Frag): Tag = copyMe(a(targetBlank, href := url)(name))

  def copyMeContent(url: Url, name: Frag): Tag = copyMeLink(url, name)(cls := "fetch-content")

  def copyMeInput(content: String): Tag =
    copyMe(input(spellcheck := "false", readonly, value := content))

  private def copyMe(target: Tag): Tag =
    div(cls := "copy-me")(
      target(cls := "copy-me__target"),
      button(cls := "copy-me__button button button-metal", dataIcon := Icon.Clipboard)
    )

trait HtmlHelper:

  def richText(rawText: String, nl2br: Boolean = true, expandImg: Boolean = true)(using NetDomain): Frag

  protected def isProd: Boolean

  def testId(id: String): Modifier = if isProd then emptyFrag else attr("data-testid") := id

  export HtmlHelper.*
  export scalalib.StringOps.{ shorten, urlencode, addQueryParam, addQueryParams }
