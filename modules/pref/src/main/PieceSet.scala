package lila.pref

import play.api.libs.json.*

import lila.common.Json.given

opaque type Featured = Boolean
object Featured extends YesNo[Featured]

case class PieceSet private[pref] (name: String, featured: Featured = Featured.No):

  override def toString = name

sealed trait PieceSetObject:
  given Writes[PieceSet] = Json.writes[PieceSet]

  def default = all.head
  val all: List[PieceSet]

  lazy val allByName = all.mapBy(_.name)

  def get(name: String): PieceSet = allByName.getOrElse(name, default)
  def get(name: Option[String]): PieceSet = name.fold(default)(get)

  def contains(name: String) = allByName contains name

object PieceSet extends PieceSetObject:

  // chessmen: only sets whose license allows commercial use (see COPYING.md and MODIFICATIONS.md).
  // Removed: non-commercial (CC BY-NC-SA, "personal non commercial use") and unclear licenses.
  val all = List(
    PieceSet("cburnett", Featured.Yes),
    PieceSet("merida", Featured.Yes),
    PieceSet("pirouetti"),
    PieceSet("chessnut"),
    PieceSet("kosal", Featured.Yes),
    PieceSet("fantasy"),
    PieceSet("spatial"),
    PieceSet("celtic"),
    PieceSet("pixel"),
    PieceSet("firi"),
    PieceSet("rhosgfx", Featured.Yes),
    PieceSet("papercut"),
    PieceSet("governor"),
    PieceSet("shahi-ivory-brown"),
    PieceSet("mpchess", Featured.Yes),
    PieceSet("kiwen-suwi"),
    PieceSet("totoy"),
    PieceSet("shapes"),
    PieceSet("letter")
  )

object PieceSet3d extends PieceSetObject:

  val all = List(
    PieceSet("Basic", Featured.Yes),
    PieceSet("Wood", Featured.Yes),
    PieceSet("Metal"),
    PieceSet("RedVBlue", Featured.Yes),
    PieceSet("ModernJade"),
    PieceSet("ModernWood", Featured.Yes),
    PieceSet("Glass"),
    PieceSet("Trimmed", Featured.Yes),
    PieceSet("Experimental", Featured.Yes),
    // chessmen: "Staunton" removed (author and license unclear, see COPYING.md)
    PieceSet("CubesAndPi", Featured.Yes)
  )
