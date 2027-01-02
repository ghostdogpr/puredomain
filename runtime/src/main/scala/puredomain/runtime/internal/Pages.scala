package puredomain.runtime.internal

import puredomain.Page
import puredomain.internal.PageRequest
import puredomain.runtime.Store
import puredomain.runtime.internal.Records.Content

private[runtime] object Pages {

  def read[A](store: Store, group: String, contents: String, page: PageRequest[?])(lineOf: (String, Content) => Option[A]): Page[A] = {
    val size = page.count.max(0).min(Int.MaxValue - 1)
    val all  = store.list(group, page.after.filter(Ranks.isRank), page.isNewestFirst, size + 1)
    val rows = all.take(size)
    val keys = rows.map((rank, row) => (rank, Keys.of(contents, row.text)))
    val last = store.get(keys.map(_._2).toSet)
    val some = for {
      (rank, key) <- keys
      row         <- last.get(key)
      content     <- Content.in(row.text)
      line        <- lineOf(rank, content)
    } yield line
    Page(some, rows.lastOption.filter(_ => all.sizeIs > size).map(_._1))
  }
}
