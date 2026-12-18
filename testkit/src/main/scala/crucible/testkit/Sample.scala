package crucible.testkit

import scala.annotation.publicInBinary

import crucible.{minute, seconds, Duration}
import crucible.testkit.internal.Derivation

/**
  * A few values of a type, at least one, which exploration sends as commands and contexts. Numbers are 0, 1, 2 and -1,
  * strings are "a" and "b", durations are 0 seconds and 1 minute, and an option or a list is empty or holds one sample.
  * Enums, sealed traits and case classes get theirs from the samples of their cases and fields, and a case class has at
  * most 64 combinations of them. A given in scope replaces the samples of its type, including inside commands:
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
    * The samples of a case class, made by `make` from samples of its fields: every combination when there are at most
    * 64, otherwise the first sample of each field, then each other sample of each field with the first ones of the
    * others, then the other combinations in order, up to 64.
    */
  @publicInBinary private[testkit] def product[A](fields: List[Sample[?]], make: Product => A): Sample[A] = {
    val firsts                                        = fields.map(_.first)
    def all(vs: List[List[Any]]): Iterator[List[Any]] = vs match {
      case Nil       => Iterator(Nil)
      case v :: rest => v.iterator.flatMap(head => all(rest).map(head :: _))
    }
    val varied                                        = fields.zipWithIndex.flatMap((f, i) => f.more.map(firsts.updated(i, _)))
    val others                                        = (varied.iterator ++ all(fields.map(_.values))).filterNot(_ == firsts).distinct.take(63)
    def build(values: List[Any])                      = make(Tuple.fromArray(values.toArray))
    new Sample(build(firsts), others.map(build).toList)
  }

  @publicInBinary private[testkit] def option[A](sample: Sample[A]): Sample[Option[A]] = new Sample(None, sample.values.map(Some(_)))
  @publicInBinary private[testkit] def list[A](sample: Sample[A]): Sample[List[A]]     = new Sample(Nil, sample.values.map(List(_)))
}
