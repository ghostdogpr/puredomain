package puredomain.testkit.internal

// `make` returns the sample with other numbers, or nothing if a constructor refuses them.
final class Template[+A] private (val value: A, val numbers: List[Number], val make: (Place => Option[BigInt]) -> Option[A]) {
  private val starts = numbers.map(n => (n.place, n.start)).toMap

  def map[B](f: A -> B): Template[B]                  = new Template(f(value), numbers, make(_).map(f))
  def in(part: Int): Template[A]                      =
    new Template(value, numbers.map(n => n.copy(place = part :: n.place)), values => make(place => values(part :: place)))
  def replace(place: Place, value: BigInt): Option[A] = make(starts.updated(place, value).get)
}

object Template {
  private val maxCombinations = 256

  def apply[A](numbers: List[Number])(make: (Place => Option[BigInt]) -> Option[A]): Option[Template[A]] =
    starts(numbers)
      .map(numbers.zip(_).map((n, start) => n.copy(start = start)))
      .flatMap(numbers => make(numbers.map(n => (n.place, n.start)).toMap.get).map(new Template(_, numbers, make)))
      .nextOption()

  // Constructors often refuse numbers that are too small or in the wrong order.
  private def starts(numbers: List[Number]): Iterator[List[BigInt]] =
    if (numbers.isEmpty) Iterator(Nil)
    else {
      val same      = Number.simple.iterator.map(n => numbers.map(_ => n)) ++ Iterator(numbers.map(_.max), numbers.map(_.min))
      val ascending = Number.powers.sliding(numbers.size).toList
      Iterator(numbers.map(_.start)) ++
        (same ++ ascending ++ ascending.map(_.reverse)).filter(_.zip(numbers).forall((n, number) => n >= number.min && n <= number.max)) ++
        Combinations.byRank(numbers.map(n => (n.start :: n.simple).distinct)).take(maxCombinations)
    }

  def product[A](parts: List[Template[Any]])(build: List[Any] -> Option[A]): Option[Template[A]] = {
    val fields = parts.zipWithIndex.map(_.in(_))
    Template(fields.flatMap(_.numbers)) { values =>
      val args = fields.flatMap(_.make(values))
      Option.when(args.size == fields.size)(args).flatMap(build)
    }
  }
}

final case class Number(place: Place, start: BigInt, min: BigInt, max: BigInt) {
  def simple: List[BigInt] = Number.simple.filter(n => n > min && n < max) ::: List(min, max)
}

object Number {
  val powers: List[BigInt] = List.iterate(BigInt(1), 65)(_ * 2)
  val simple: List[BigInt] = BigInt(0) :: powers.flatMap(n => List(n, -n))
}

// The position of the case or of the field at each level, from the outside.
type Place = List[Int]
