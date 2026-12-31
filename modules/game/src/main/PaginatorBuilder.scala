package lila.game

import scalalib.paginator.*

import lila.core.game.Game
import lila.db.dsl.*
import lila.db.paginator.*

final class PaginatorBuilder(gameRepo: GameRepo)(using Executor):

  import BSONHandlers.gameHandler

  def recentlyCreated(selector: Bdoc, nb: Option[Int] = None) =
    apply(selector, Query.sortCreated, nb)

  // chessmen: the player's own games page (/my-games), more games per page than the default 12
  def recentlyCreatedPaged(selector: Bdoc, perPage: Int)(page: Int): Fu[Paginator[Game]] =
    Paginator(noCacheAdapter(selector, Query.sortCreated), currentPage = page, maxPerPage = MaxPerPage(perPage))

  // chessmen: M-351, the ids of the player's newest finished games (My games shows only these and running games)
  def chessmenNewestFinished(me: UserId, nb: Int): Fu[List[GameId]] =
    import lila.db.dsl.given
    gameRepo.coll.primitive[GameId](ChessmenMyGames.finished(me), Query.sortCreated, nb, "_id")

  def apply(selector: Bdoc, sort: Bdoc, nb: Option[Int] = None)(page: Int): Fu[Paginator[Game]] =
    apply(nb.fold[AdapterLike[Game]](noCacheAdapter(selector, sort)) { cached =>
      noCacheAdapter(selector, sort).withNbResults(fuccess(cached))
    })(page)

  private def apply(adapter: AdapterLike[Game])(page: Int): Fu[Paginator[Game]] =
    paginator(adapter, page)

  private def noCacheAdapter(selector: Bdoc, sort: Bdoc) = Adapter[Game](
    collection = gameRepo.coll,
    selector = selector,
    projection = none,
    sort = sort,
    _.sec
  )

  private def paginator(adapter: AdapterLike[Game], page: Int): Fu[Paginator[Game]] =
    Paginator(adapter, currentPage = page, maxPerPage = MaxPerPage(12))
