package crucible.testkit

import scala.annotation.publicInBinary

import crucible.testkit.internal.Derivation

/**
  * A few values of a type, at least one, which exploration sends as commands and contexts. Numbers are 0, 1, 2 and -1,
  * a string is "a", or "a" and "b" in a context so that two callers are explored, and an option or a list is empty or
  * holds one sample. Enums, sealed traits and case classes get theirs from the samples of their cases and fields. A
  * given in scope replaces the samples of its type, including inside commands:
  * {{{
  * given Sample[Int] = Sample(0, 1, 5, -1)
  * }}}
  */
final class Sample[A] private (val first: A, private val more: List[A]) {

  /**
    * Every sample, the first one first.
    */
  def values: List[A] = first :: more
}

object Sample extends LowPrioritySamples {

  /**
    * The samples `first` and `more`, in this order, each once.
    */
  def apply[A](first: A, more: A*): Sample[A] = new Sample(first, more.toList.distinct.filterNot(_ == first))

  /**
    * The samples of `A`: its given samples, or those derived from its cases and fields.
    */
  inline def of[A]: Sample[A] = ${ Derivation.sample[A]('{ false }) }

  /**
    * The samples of a context `A`, in which a string is "a" or "b" unless a given says otherwise.
    */
  inline def callers[A]: Sample[A] = ${ Derivation.sample[A]('{ true }) }

  given Sample[Int]            = Sample(0, 1, 2, -1)
  given Sample[Long]           = Sample(0L, 1L, 2L, -1L)
  given string: Sample[String] = Sample("a")
  given Sample[Boolean]        = Sample(false, true)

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
    def made(values: List[Any])                       = make(Tuple.fromArray(values.toArray))
    new Sample(made(firsts), others.map(made).toList)
  }

  @publicInBinary private[testkit] def option[A](sample: Sample[A]): Sample[Option[A]] = new Sample(None, sample.values.map(Some(_)))
  @publicInBinary private[testkit] def list[A](sample: Sample[A]): Sample[List[A]]     = new Sample(Nil, sample.values.map(List(_)))
}

trait LowPrioritySamples {

  /**
    * The context of an aggregate that reads none, such as `Any`, whose only sample is `()`.
    */
  given unit[A >: Unit]: Sample[A] = Sample(())
}
