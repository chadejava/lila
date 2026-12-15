package lila.lobby

export lila.core.lilaism.Lilaism.{ *, given }
export lila.common.extensions.*

private lazy val logger = lila.log("lobby")

/* chessmen: waiting statistics for guests (TASK #005 phase 2b), same format as lila.pool.waitLog:
 * no account, name, rating, IP or browser id. */
private[lobby] object waitLog:
  private val log = lila.log("cmwait")
  def apply(ev: String, sid: String, tc: String, extra: String = ""): Unit =
    log.info(s"cmwait t=${java.time.Instant.now} ev=$ev sid=$sid tc=$tc who=guest$extra")
  def since(start: Instant): String =
    f" wait=${(java.time.Instant.now.toEpochMilli - start.toEpochMilli) / 1000d}%.1f"
