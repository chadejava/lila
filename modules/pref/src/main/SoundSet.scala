package lila.pref

final class SoundSet private (val key: String, val name: String):

  override def toString = key

  def cssClass = key

object SoundSet:

  // chessmen: default is SFX (AGPL). "standard" has no free license in COPYING.md and is not offered;
  // saved "standard" preferences fall back to this default.
  val default = new SoundSet("sfx", "SFX")
  val silent = new SoundSet("silent", "Silent")
  val speech = new SoundSet("speech", "Speech")

  val list = List(
    silent,
    default,
    new SoundSet("piano", "Piano"),
    new SoundSet("nes", "NES"),
    new SoundSet("futuristic", "Futuristic"),
    // chessmen: lisp (CC BY-NC-SA) and thud, woodland, robot, music (no free license in COPYING.md) removed
    speech
  )

  val allByKey = list.mapBy(_.key)
  val allByName = list.mapBy(_.name)

  def apply(key: String) = allByKey.getOrElse(key.toLowerCase, default)

  def contains(key: String) = allByKey contains key.toLowerCase

  def name2key(name: String): String =
    allByName.get(name).fold(name.toLowerCase)(_.key)
