package puredomain.testkit

import java.time.{Instant, LocalDate}
import java.util.UUID

import scala.annotation.publicInBinary
import scala.util.Try

import puredomain.{minute, seconds, Duration}
import puredomain.testkit.internal.{Combinations, Coverage, Derivation, Number, Place, Template}

/**
  * Supplies ids, commands and contexts for `check` and `explore`. Samples for enums, sealed traits and case classes
  * are derived from their cases and fields.
  *
  * A given `Sample[A]` replaces all samples of that type, including numeric extremes and values around detected
  * limits.
  */
final class Sample[A] private (
  val first: A,
  private[testkit] val choose: (Coverage, Place => List[BigInt]) -> List[Template[A]],
  private[testkit] val templates: List[Template[A]]
) {

  /**
    * The samples before `check` and `explore` add extra numbers, texts and UUIDs.
    */
  def values: List[A] = choose(Coverage.All, _ => Nil).map(_.value)

  private def in(part: Int): Sample[A] =
    new Sample(first, (coverage, others) => choose(coverage, place => others(part :: place)).map(_.in(part)), templates.map(_.in(part)))
}

object Sample {
  given unit: Sample[Unit] = Sample(())

  /**
    * Keeps the first occurrence of each distinct sample.
    */
  def apply[A](first: A, more: A*): Sample[A] = {
    val values = constants(first :: more.toList.distinct.filterNot(_ == first))
    new Sample(first, (_, _) => values, values)
  }

  /**
    * Uses the given samples for `A` or derives them from its cases and fields.
    */
  inline def of[A]: Sample[A] = ${ Derivation.sample[A] }

  given Sample[Int]      = number(Int.MinValue, Int.MaxValue)(_.toInt)
  given Sample[Long]     = number(Long.MinValue, Long.MaxValue)(_.toLong)
  given Sample[BigInt]   = number(BigInt(Long.MinValue) - 1, BigInt(Long.MaxValue) + 1)(identity)
  given Sample[String]   = text(letters)
  given Sample[Boolean]  = Sample(false, true)
  given Sample[Duration] = Sample(0.seconds, 1.minute)
  given Sample[Instant]  = Sample(Instant.EPOCH, Instant.EPOCH.plusSeconds(60), Instant.EPOCH.minusSeconds(60))

  given Sample[BigDecimal] = number(BigInt(Long.MinValue) - 1, BigInt(Long.MaxValue) + 1, BigDecimal("0.5"))(BigDecimal(_))
  given Sample[Double]     = number(BigInt(Long.MinValue) - 1, BigInt(Long.MaxValue) + 1, 0.5)(_.toDouble)
  given Sample[LocalDate]  = Sample(LocalDate.EPOCH, LocalDate.EPOCH.plusDays(1), LocalDate.EPOCH.minusDays(1))
  given Sample[UUID]       = text(n => new UUID(0, n.toLong + 1))

  private def number[A](min: BigInt, max: BigInt, more: A*)(from: BigInt -> A): Sample[A] =
    new Sample(
      from(0),
      (_, others) => constants((List[BigInt](0, 1, 2, -1).map(from) ++ more ++ others(Nil).map(from)).distinct),
      Template(List(Number(Nil, 1, min, max)))(_(Nil).map(from)).toList
    )

  private def constants[A](values: List[A]): List[Template[A]] = values.flatMap(value => Template(Nil)(_ => Some(value)))

  private def text[A](from: BigInt -> A): Sample[A] = {
    def texts(coverage: Coverage) = coverage.texts.flatMap(n => Template(Nil, List(Nil))(values => Some(from(values(Nil).getOrElse(n)))))
    new Sample(from(0), (coverage, _) => texts(coverage), texts(Coverage.Each))
  }

  private def letters(n: BigInt): String = if (n < 0) "" else s"${letters(n / 26 - 1)}${('a' + (n % 26).toInt).toChar}"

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
      Combinations.of(fields.map(_.choose(coverage, others)), coverage)(Template.product(_)(accept))

    val first = all(Coverage.All, _ => Nil).headOption.orElse(templates.headOption.map(_.withoutNumbers))
    new Sample(
      first.fold(build(samples.map(_.first)))(_.value),
      (coverage, others) =>
        all(coverage, others) match {
          case Nil    => first.toList
          case values => values
        },
      templates
    )
  }

  @publicInBinary private[testkit] def emptyOr[A, B](sample: Sample[A], empty: B)(wrap: A -> B): Sample[B] =
    sum(Sample(empty), List(new Sample(wrap(sample.first), sample.choose(_, _).map(_.map(wrap)), sample.templates.map(_.map(wrap)))))

  // One element twice, near the start because later samples only appear with few values of the other fields. Rules often
  // refuse the first element, such as an order line with a quantity of zero, so it is the second one if there is one.
  @publicInBinary private[testkit] def collection[A, B](sample: Sample[A])(from: List[A] -> B): Sample[B] = {
    val base  = emptyOr(sample, from(Nil))(a => from(List(a)))
    val again = sample.values.lift(1).getOrElse(sample.first)
    val twice = constants(List(from(List(again, again))).filterNot(_ == from(List(again))))
    new Sample(base.first, (coverage, others) => base.choose(coverage, others).patch(3, twice, 0), base.templates)
  }
}
