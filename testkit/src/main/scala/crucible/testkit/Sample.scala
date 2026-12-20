package crucible.testkit

import scala.annotation.publicInBinary
import scala.util.Try

import crucible.{minute, seconds, Duration}
import crucible.testkit.internal.Derivation

/**
  * A few values of a type, at least one, which exploration sends as commands and contexts. An `Int` or a `Long` is 0, 1, 2 or -1,
  * strings are "a" and "b", durations are 0 seconds and 1 minute, and an option or a list is empty or holds one sample.
  * Enums, sealed traits and case classes get theirs from the samples of their cases and fields, and a case class has at
  * most 64 combinations of them, those of the earlier samples first, without those that its constructor refuses. A given in
  * scope replaces the samples of its type, including inside commands:
  * {{{
  * given Sample[Int] = Sample(0, 1, 5, -1)
  * }}}
  * Exploration only reaches the states that these values lead to, so a rule that only breaks with another value, such as
  * a larger amount, needs a given that includes it.
  */
final class Sample[A] private (val first: A, private val more: List[A]) {

  /**
    * Every sample, the first one first.
    */
  def values: List[A] = first :: more
}

object Sample {

  /**
    * The context of an aggregate that reads none, whose only sample is `()`.
    */
  given unit: Sample[Unit] = Sample(())

  /**
    * The samples `first` and `more`, in this order, each once.
    */
  def apply[A](first: A, more: A*): Sample[A] = new Sample(first, more.toList.distinct.filterNot(_ == first))

  /**
    * The samples of `A`: its given samples, or those derived from its cases and fields.
    */
  inline def of[A]: Sample[A] = ${ Derivation.sample[A] }

  given Sample[Int]      = Sample(0, 1, 2, -1)
  given Sample[Long]     = Sample(0L, 1L, 2L, -1L)
  given Sample[String]   = Sample("a", "b")
  given Sample[Boolean]  = Sample(false, true)
  given Sample[Duration] = Sample(0.seconds, 1.minute)

  @publicInBinary private[testkit] def sum[A](first: Sample[? <: A], more: List[Sample[? <: A]]): Sample[A] =
    new Sample(first.first, first.more ++ more.flatMap(_.values))

  /**
    * The samples of a case class, made by `make` from samples of its fields: up to 64 combinations, ordered by the product
    * of the positions of their samples, so that a field with many samples leaves room for the others. It leaves out those
    * that `make` fails on, unless the first 4096 all do.
    */
  @publicInBinary private[testkit] def product[A](fields: List[Sample[?]], make: Product => A): Sample[A] = {
    def build(values: List[Any]) = make(Tuple.fromArray(values.toArray))

    // The combinations whose positions, which start at 1, have `rank` as their product.
    def combine(fields: List[Sample[?]], rank: Int): Iterator[List[Any]] = fields match {
      case Nil           => if (rank == 1) Iterator(Nil) else Iterator.empty
      case field :: rest =>
        field.values.iterator.zip(Iterator.range(1, rank + 1)).flatMap { (value, position) =>
          if (rank % position == 0) combine(rest, rank / position).map(value :: _) else Iterator.empty
        }
    }

    val ranks        = fields.foldLeft(1)((size, field) => (size * field.values.size.min(4096)).min(4096))
    val combinations = Iterator.range(1, ranks + 1).flatMap(combine(fields, _)).take(4096)
    combinations.flatMap(values => Try(build(values)).toOption).take(64).toList match {
      case first :: more => new Sample(first, more)
      case Nil           => new Sample(build(fields.map(_.first)), Nil)
    }
  }

  @publicInBinary private[testkit] def option[A](sample: Sample[A]): Sample[Option[A]] = new Sample(None, sample.values.map(Some(_)))
  @publicInBinary private[testkit] def list[A](sample: Sample[A]): Sample[List[A]]     = new Sample(Nil, sample.values.map(List(_)))
}
