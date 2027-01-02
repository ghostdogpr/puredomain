package puredomain.testkit.internal

import scala.collection.mutable
import scala.util.Random

// The values of any `size` fields of a case class appear together at least once.
final case class Coverage(size: Int, texts: List[Int])

object Coverage {
  val Each: Coverage         = Coverage(1, List(0, 1))
  val Pairs: Coverage        = Coverage(2, List(0, 1, 2))
  // The text -1 is empty.
  val All: Coverage          = Coverage(Int.MaxValue, List(0, 1, 2, 3, -1))
  val values: List[Coverage] = List(Each, Pairs, All)
}

object Combinations {
  private val maxSize       = 64
  private val maxCandidates = 4096

  def of[A, B](fields: List[List[A]], coverage: Coverage)(build: List[A] -> Option[B]): List[B] =
    if (fields.exists(_.isEmpty)) Nil
    else if (fields.size <= coverage.size) byRank(fields).take(maxCandidates).flatMap(build).take(maxSize).toList
    else {
      val entries    = fields.zipWithIndex.map((field, i) => field.zipWithIndex.map((value, j) => (value, i + j * fields.size)))
      val random     = new Random(0)
      val candidates =
        rows(entries, fields.map(_.size).maxOption.getOrElse(0))(identity) :::
          byRank(entries).take(maxCandidates / 4).toList :::
          rows(entries, maxCandidates / 4)(random.shuffle(_))
      val groups     = mutable.HashMap.empty[List[Int], Int]
      cover(for {
        candidate <- candidates.distinctBy(_.map(_._2)).toVector
        sample    <- build(candidate.map(_._1))
      } yield (sample, candidate.map(_._2).combinations(coverage.size).map(group => groups.getOrElseUpdate(group, groups.size)).toArray))
    }

  private def cover[B](candidates: Vector[(B, Array[Int])]): List[B] = {
    val known                                 = mutable.BitSet.empty
    def gain(candidate: (B, Array[Int])): Int = candidate._2.count(!known.contains(_))
    Iterator
      .unfold(()) { _ =>
        candidates.maxByOption(gain).filter(gain(_) > 0).map { (sample, groups) =>
          known ++= groups
          (sample, ())
        }
      }
      .take(maxSize)
      .toList
  }

  private def rows[A](fields: List[List[A]], count: Int)(order: List[A] => List[A]): List[List[A]] =
    fields.map(field => Iterator.continually(order(field)).flatten.take(count).toList).transpose

  // All the combinations, ordered by the product of the positions of their values, so that a field with many values
  // leaves room for the others.
  def byRank[A](fields: List[List[A]]): Iterator[List[A]] = {
    def combine(fields: List[List[A]], rank: Int): Iterator[List[A]] = fields match {
      case Nil           => if (rank == 1) Iterator(Nil) else Iterator.empty
      case field :: rest =>
        field.iterator.zip(Iterator.range(1, rank + 1)).flatMap { (value, position) =>
          if (rank % position == 0) combine(rest, rank / position).map(value :: _) else Iterator.empty
        }
    }
    val ranks                                                        = fields.foldLeft(1)((size, field) => (size * field.size.min(maxCandidates)).min(maxCandidates))
    Iterator.range(1, ranks + 1).flatMap(combine(fields, _))
  }
}
