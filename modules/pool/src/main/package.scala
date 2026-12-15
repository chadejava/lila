package lila.pool

export lila.core.lilaism.Lilaism.{ *, given }
export lila.common.extensions.*

private lazy val logger = lila.log("pool")

/* chessmen: waiting statistics (TASK #005 phase 2b). One log line per search event, no account, name,
 * rating, IP or browser id: a random search id (sid), the time control, guest or member, seconds waited.
 * Read by chessmen/tools/wait_report.py. Logger name "cmwait". */
private[pool] object waitLog:
  private val log = lila.log("cmwait")
  def apply(ev: String, sid: String, tc: String, extra: String = ""): Unit =
    log.info(s"cmwait t=${java.time.Instant.now} ev=$ev sid=$sid tc=$tc who=member$extra")
  def since(start: Instant): String =
    f" wait=${(java.time.Instant.now.toEpochMilli - start.toEpochMilli) / 1000d}%.1f"
