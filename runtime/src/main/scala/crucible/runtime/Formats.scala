package crucible.runtime

import scala.annotation.publicInBinary

import crucible.{Model, Subscriber}
import crucible.runtime.internal.FormatsMacro

/**
  * How the types of a model with the context `C`, the aggregates `G` and the views and policies `W` are encoded. It is derived
  * where the runtime is created, from the given [[Json]] of each type.
  */
final class Formats[C, G, W] @publicInBinary private[runtime] (
  private[runtime] val aggregates: List[Formats.Aggregate[C, ?, ?, ?, ?, ?]],
  private[runtime] val views: List[Formats.View[?, ?]],
  private[runtime] val policies: List[Formats.Policy]
)

object Formats {

  inline given derived: [C, G <: Model.Member[C], W <: Subscriber] => Formats[C, G, W] = ${ FormatsMacro.derive[C, G, W] }

  /**
    * The formats of `aggregate`, an aggregate or a state machine named `name`, whose ids are of type `I`, and so on.
    * `state` is what gives the state from the events, which the runtime keeps in its place for an event-sourced aggregate, or the
    * format of the state. `outcomes` gives the formats of the outcomes of a command.
    */
  final class Aggregate[C, X, I, S, Ev, Cmd] @publicInBinary private[runtime] (
    private[runtime] val aggregate: Model.Member[C] {
      type Context = X; type Id = I; type State = S; type Event = Ev; type AnyCommand = Cmd
    },
    private[runtime] val name: String,
    private[runtime] val context: Json[X],
    private[runtime] val contextOf: C -> X,
    private[runtime] val id: Json[I],
    private[runtime] val state: Either[(S, Ev) -> S, Json[S]],
    private[runtime] val event: Json[Ev],
    private[runtime] val command: Json[Cmd],
    private[runtime] val outcomes: Cmd -> Outcomes
  ) {

    // The events are those of the aggregate that each source names, but the compiler can't tell.
    private[runtime] def handlers[R](on: Subscriber.Sources[Subscriber.Source[R]]): List[((I, Ev)) -> R] =
      on.all.filter(_.aggregate eq aggregate).map(_.handle.asInstanceOf[((I, Ev)) -> R])
  }

  final class View[K, A] @publicInBinary private[runtime] (
    private[runtime] val view: crucible.View[K, A],
    private[runtime] val name: String,
    private[runtime] val key: Json[K],
    private[runtime] val value: Json[A]
  )

  /**
    * The name of `policy`, with which its work and its dead letters are stored.
    */
  final class Policy @publicInBinary private[runtime] (private[runtime] val policy: crucible.Policy[?], private[runtime] val name: String)

  /**
    * The formats of the outcomes of one command. A rejection has one of the types that the command declares, whose name is
    * stored with it.
    */
  final class Outcomes @publicInBinary private[runtime] (reply: Json[?], rejections: List[Rejection]) {

    private[runtime] def encode(outcome: Either[Any, Any]): (rejection: Option[String], value: String) = outcome match {
      case Right(value)    => (None, any(reply).encode(value))
      case Left(rejection) =>
        rejections.find(_.is(rejection)) match {
          case Some(one) => (Some(one.name), any(one.format).encode(rejection))
          case None      => throw CodecFailure(new IllegalArgumentException(s"$rejection isn't a declared rejection."))
        }
    }

    private[runtime] def decode(rejection: Option[String], value: String): Either[Any, Any] = rejection match {
      case None       => Right(reply.decode(value))
      case Some(name) =>
        rejections.find(_.name == name) match {
          case Some(one) => Left(one.format.decode(value))
          case None      => throw CodecFailure(new IllegalArgumentException(s"$name isn't a declared rejection any more."))
        }
    }

    // The value has the type of the format, since it is the outcome of the command that declares it.
    private def any(format: Json[?]): Json[Any] = format.asInstanceOf[Json[Any]]
  }

  final class Rejection @publicInBinary private[runtime] (
    private[runtime] val name: String,
    private[runtime] val is: Any -> Boolean,
    private[runtime] val format: Json[?]
  )
}
