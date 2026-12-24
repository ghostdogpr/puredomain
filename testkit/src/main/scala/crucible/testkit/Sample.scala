package crucible.testkit

import java.time.Instant

import scala.annotation.publicInBinary
import scala.util.Try

import crucible.{minute, seconds, Duration}
import crucible.testkit.internal.{Combinations, Coverage, Derivation, Number, Place, Template}

/**
  * Values that `check` and `explore` use for ids, commands and contexts. The testkit derives samples for enums, sealed
  * traits and case classes from their cases and fields.
  *
  * For `Int`, `Long` and `BigInt` in commands, the testkit tries extreme values and both sides of any limits it
  * finds. A given replaces all samples of its type, including those extra values. For example, with
  * `given Sample[Int] = Sample(10_000)`, the testkit tries only 10,000 for every `Int` field.
  */
final class Sample[A] private (
  val first: A,
  // The samples of a step of an exploration, where the number at each place also has the values that it is given.
  private[testkit] val choose: (Coverage, Place => List[BigInt]) -> List[A],
  private[testkit] val templates: List[Template[A]]
) {

  /**
    * The samples before `check` and `explore` add extra values for numbers in commands.
    */
  def values: List[A] = choose(Coverage.All, _ => Nil)
}

object Sample {
  given unit: Sample[Unit] = Sample(())

  /**
    * These samples, each once.
    */
  def apply[A](first: A, more: A*): Sample[A] = {
    val values = first :: more.toList.distinct.filterNot(_ == first)
    new Sample(first, (_, _) => values, values.flatMap(value => Template(Nil)(_ => Some(value))))
  }

  /**
    * The given samples of `A`, or else those derived from its cases and fields.
    */
  inline def of[A]: Sample[A] = ${ Derivation.sample[A] }

  given Sample[Int]      = number(Int.MinValue, Int.MaxValue)(_.toInt)
  given Sample[Long]     = number(Long.MinValue, Long.MaxValue)(_.toLong)
  given Sample[BigInt]   = number(BigInt(Long.MinValue) - 1, BigInt(Long.MaxValue) + 1)(identity)
  given Sample[String]   = Sample("a", "b")
  given Sample[Boolean]  = Sample(false, true)
  given Sample[Duration] = Sample(0.seconds, 1.minute)
  given Sample[Instant]  = Sample(Instant.EPOCH, Instant.EPOCH.plusSeconds(60), Instant.EPOCH.minusSeconds(60))

  private def number[A](min: BigInt, max: BigInt)(from: BigInt -> A): Sample[A] =
    new Sample(
      from(0),
      (_, others) => (List[BigInt](0, 1, 2, -1) ++ others(Nil)).distinct.map(from),
      Template(List(Number(Nil, 1, min, max)))(_(Nil).map(from)).toList
    )

  @publicInBinary private[testkit] def sum[A](first: Sample[? <: A], more: List[Sample[? <: A]]): Sample[A] = {
    val cases = (first :: more).zipWithIndex
    new Sample(
      first.first,
      (coverage, others) => cases.flatMap((sample, i) => sample.choose(coverage, place => others(i :: place))),
      cases.flatMap((sample, i) => sample.templates.map(_.in(i)))
    )
  }

  @publicInBinary private[testkit] def product[A](samples: List[Sample[?]], make: Product -> A): Sample[A] = {
    val fields                                                 = samples.zipWithIndex
    def build(values: List[Any])                               = make(Tuple.fromArray(values.toArray))
    def accept(values: List[Any]): Option[A]                   = Try(build(values)).toOption
    val templates                                              = Combinations.of(samples.map(_.templates), Coverage.Each)(Template.product(_)(accept))
    def all(coverage: Coverage, others: Place => List[BigInt]) =
      Combinations.of(fields.map((sample, i) => sample.choose(coverage, place => others(i :: place))), coverage)(accept)

    val first = all(Coverage.All, _ => Nil).headOption.orElse(templates.headOption.map(_.value)).getOrElse(build(samples.map(_.first)))
    new Sample(
      first,
      (coverage, others) =>
        all(coverage, others) match {
          case Nil    => List(first)
          case values => values
        },
      templates
    )
  }

  @publicInBinary private[testkit] def option[A](sample: Sample[A]): Sample[Option[A]] = emptyOr(sample, None)(Some(_))
  @publicInBinary private[testkit] def list[A](sample: Sample[A]): Sample[List[A]]     = emptyOr(sample, Nil)(List(_))

  private def emptyOr[A, B](sample: Sample[A], empty: B)(wrap: A -> B): Sample[B] =
    sum(Sample(empty), List(new Sample(wrap(sample.first), sample.choose(_, _).map(wrap), sample.templates.map(_.map(wrap)))))
}
