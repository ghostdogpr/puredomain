package puredomain.internal

import scala.NamedTuple.NamedTuple
import scala.annotation.implicitNotFound
import scala.deriving.Mirror
import scala.language.experimental.safe

/**
  * Builds the case class `C` from the values of its fields, `V`, which is a tuple if there are several.
  */
@implicitNotFound("The Command of a transaction must be a case class with at least one field.")
final class Fields[C, V] private[internal] (private[puredomain] val make: V -> C)

object Fields extends SeveralFields {
  given one: [C, V] => (command: Mirror.ProductOf[C] { type MirroredElemTypes = V *: EmptyTuple }) => Fields[C, V] =
    new Fields(value => command.fromProduct(Tuple1(value)))
}

private[internal] trait SeveralFields {
  given several: [C, Names <: Tuple, V <: NonEmptyTuple]
    => (command: Mirror.ProductOf[C] {
      type MirroredElemLabels = Names; type MirroredElemTypes = V
    }) => Fields[C, NamedTuple[Names, V]] = new Fields(values => command.fromProduct(values.toTuple))
}
