package puredomain.testkit

import java.time.{Instant, LocalDate}
import java.util.UUID

import scala.annotation.publicInBinary
import scala.util.Try

import puredomain.{minute, seconds, Duration}
import puredomain.testkit.internal.{Combinations, Coverage, Derivation, Number, Place, Template}

/**
  * Values that `check` and `explore` use for ids, commands and contexts. The testkit derives samples for enums, sealed
  * traits and case classes from their cases and fields.
  *
  * For `Int`, `Long`, `BigInt` and `BigDecimal` in commands, the testkit tries extreme values and both sides of any limits it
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

  private def in(part: Int): Sample[A] =
    new Sample(first, (coverage, others) => choose(coverage, place => others(part :: place)), templates.map(_.in(part)))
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

  given Sample[BigDecimal] = number(BigInt(Long.MinValue) - 1, BigInt(Long.MaxValue) + 1, BigDecimal("0.5"))(BigDecimal(_))
  given Sample[LocalDate]  = Sample(LocalDate.EPOCH, LocalDate.EPOCH.plusDays(1), LocalDate.EPOCH.minusDays(1))
  given Sample[UUID]       = Sample(new UUID(0, 1), new UUID(0, 2))

  private def number[A](min: BigInt, max: BigInt, more: A*)(from: BigInt -> A): Sample[A] =
    new Sample(
      from(0),
      (_, others) => (List[BigInt](0, 1, 2, -1).map(from) ++ more ++ others(Nil).map(from)).distinct,
      Template(List(Number(Nil, 1, min, max)))(_(Nil).map(from)).toList
    )

  @publicInBinary private[testkit] def sum[A](first: Sample[? <: A], more: List[Sample[? <: A]]): Sample[A] = {
    val cases = (first :: more).zipWithIndex.map(_.in(_))
    new Sample(first.first, (coverage, others) => cases.flatMap(_.choose(coverage, others)), cases.flatMap(_.templates))
  }

  @publicInBinary private[testkit] def product[A](samples: List[Sample[?]], make: Product -> A): Sample[A] = {
    val fields                                                 = samples.zipWithIndex.map(_.in(_))
    def build(values: List[Any])                               = make(Tuple.fromArray(values.toArray))
    def accept(values: List[Any]): Option[A]                   = Try(build(values)).toOption
    val templates                                              = Combinations.of(fields.map(_.templates), Coverage.Each)(Template.product(_)(accept))
    def all(coverage: Coverage, others: Place => List[BigInt]) =
      Combinations.of(fields.map(_.choose(coverage, others)), coverage)(accept)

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

  @publicInBinary private[testkit] def emptyOr[A, B](sample: Sample[A], empty: B)(wrap: A -> B): Sample[B] =
    sum(Sample(empty), List(new Sample(wrap(sample.first), sample.choose(_, _).map(wrap), sample.templates.map(_.map(wrap)))))
}
