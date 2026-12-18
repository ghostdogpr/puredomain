package crucible.runtime

import scala.annotation.publicInBinary
import scala.util.control.NonFatal

import crucible.{Model, Subscriber}
import crucible.runtime.Store.Format
import crucible.runtime.internal.FormatsMacro

/**
  * How a store that keeps `V`s encodes the types of a model with the context `C`, the aggregates `G` and the views and
  * policies `W`. It is derived where the runtime is created, from the store's given `F` of each type.
  */
final class Formats[C, G, W, V, F[_]] @publicInBinary private[runtime] (
  private[runtime] val context: Format[C, V],
  private[runtime] val aggregates: List[Formats.Aggregate[C, V, ?, ?, ?, ?]],
  private[runtime] val views: List[Formats.View[V, ?, ?]]
)

object Formats {

  /**
    * Encodes or decodes values with the formats of the store.
    */
  private[runtime] def convert[A](conversion: => A): A =
    try conversion
    catch { case NonFatal(error) => throw CodecFailure(error) }

  inline given derived: [C, G <: Model.Member[C], W <: Subscriber, V, F[A] <: Format[A, V]] => Formats[C, G, W, V, F] =
    ${ FormatsMacro.derive[C, G, W, V, F] }

  /**
    * The formats of `aggregate`, an aggregate or a state machine named `name`, whose ids are of type `I`, and so on.
    * `outcomes` gives those of the outcomes of a command.
    */
  final class Aggregate[C, V, I, S, Ev, Cmd] @publicInBinary private[runtime] (
    private[runtime] val aggregate: Model.Member[C] { type Id = I; type State = S; type Event = Ev; type AnyCommand = Cmd },
    private[runtime] val name: String,
    private[runtime] val id: Format[I, V],
    private[runtime] val state: Format[S, V],
    private[runtime] val event: Format[Ev, V],
    private[runtime] val command: Format[Cmd, V],
    private[runtime] val outcomes: Cmd -> Outcomes[V]
  )

  final class View[V, K, A] @publicInBinary private[runtime] (
    private[runtime] val view: crucible.View[K, A],
    private[runtime] val name: String,
    private[runtime] val key: Format[K, V],
    private[runtime] val value: Format[A, V]
  )

  /**
    * The formats of the outcomes of one command. A rejection has one of the types that the command declares, whose name is
    * stored with it.
    */
  final class Outcomes[V] @publicInBinary private[runtime] (reply: Format[?, V], rejections: List[Rejection[V, ?]]) {

    private[runtime] def encode(outcome: Either[Any, Any]): (rejection: Option[String], value: V) = outcome match {
      case Right(value)    => (None, any(reply).encode(value))
      case Left(rejection) =>
        rejections.find(_.is(rejection)) match {
          case Some(one) => (Some(one.name), any(one.format).encode(rejection))
          case None      => throw new IllegalArgumentException(s"$rejection isn't a declared rejection.")
        }
    }

    private[runtime] def decode(rejection: Option[String], value: V): Either[Any, Any] = rejection match {
      case None       => Right(reply.decode(value))
      case Some(name) =>
        rejections.find(_.name == name) match {
          case Some(one) => Left(one.format.decode(value))
          case None      => throw new IllegalArgumentException(s"$name isn't a declared rejection any more.")
        }
    }

    // The value has the type of the format, since it is the outcome of the command that declares it.
    private def any(format: Format[?, V]): Format[Any, V] = format.asInstanceOf[Format[Any, V]]
  }

  final class Rejection[V, E] @publicInBinary private[runtime] (
    private[runtime] val name: String,
    private[runtime] val is: Any -> Boolean,
    private[runtime] val format: Format[E, V]
  )

  /**
    * The format of a type without values, such as the events of an aggregate that declares none.
    */
  def none[A, V]: Format[A, V] = new Format[A, V] {
    def encode(value: A): V  = throw new IllegalArgumentException(s"$value has no format.")
    def decode(stored: V): A = throw new IllegalArgumentException(s"$stored has no format.")
  }
}
