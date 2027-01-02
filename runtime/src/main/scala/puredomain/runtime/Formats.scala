package puredomain.runtime

import scala.annotation.publicInBinary

import puredomain.{Decider, EventSourced, StateKeeper, Subscriber}
import puredomain.internal.{First, Handler, StateIndex}
import puredomain.runtime.internal.{Codecs, FormatsMacro, Keys}

/**
  * Collects the [[Json]] codecs derived for a model where the runtime is created.
  */
final class Formats[G, W] @publicInBinary private[runtime] (
  private[runtime] val aggregates: List[Formats.Aggregate[?, ?, ?, ?, ?]],
  private[runtime] val transactions: List[Formats.Transaction[?]],
  private[runtime] val views: List[Formats.View[?, ?]]
)

object Formats {

  inline given derived: [G <: Handler, W <: Subscriber] => Formats[G, W] = ${ FormatsMacro.derive[G, W] }

  sealed trait Recipient[C, I, Cmd] {
    private[runtime] val name: String
    private[runtime] val context: Json[C]
    private[runtime] val id: Json[I]
    private[runtime] val command: Json[Cmd]
    private[runtime] val outcomes: Cmd -> Outcomes
  }

  final class Aggregate[C, I, S, Ev, Cmd] @publicInBinary private[runtime] (
    private[runtime] val aggregate: Decider {
      type Context = C; type Id = I; type State = S; type Event = Ev; type AnyCommand = Cmd
    },
    private[runtime] val context: Json[C],
    private[runtime] val id: Json[I],
    private[runtime] val state: Json[S],
    private[runtime] val event: Json[Ev],
    private[runtime] val command: Json[Cmd],
    private[runtime] val outcomes: Cmd -> Outcomes,
    private[runtime] val indexes: List[Index[S, ?]]
  ) extends Recipient[C, I, Cmd] {
    private[runtime] val name: String = Keys.nameOf(aggregate)

    private[runtime] val evolution: Option[EventSourced[?, ?] { type State = S; type Event = Ev }] =
      Some(aggregate).collect { case one: EventSourced[?, ?] => one }

    private[runtime] val content: String = Keys.contents(name)

    // Filtering by aggregate identity fixes the id, event and state types for both casts below.
    private[runtime] def handlers[R](on: Subscriber.Sources[Subscriber.Source[R]]): List[((I, Ev)) -> R] =
      on.all.filter(_.aggregate eq aggregate).map(_.handle.asInstanceOf[((I, Ev)) -> R])

    private[runtime] def stateHandlers[R](fill: Subscriber.Sources[Subscriber.StateSource[R]]): List[((I, S)) -> R] =
      fill.all.filter(_.aggregate eq aggregate).map(_.handle.asInstanceOf[((I, S)) -> R])
  }

  final class Index[S, K] @publicInBinary private[runtime] (
    private[runtime] val name: String,
    private[runtime] val index: StateIndex[StateKeeper { type State = S }, K, ?],
    private[runtime] val key: Json[K]
  )

  final class Transaction[C] @publicInBinary private[runtime] (
    private[runtime] val transaction: puredomain.Transaction[?] { type Command = C },
    private[runtime] val command: Json[C],
    private[runtime] val outcomes: C -> Outcomes
  ) extends Recipient[Unit, Unit, C] {
    private[runtime] val name: String        = Keys.nameOf(transaction)
    private[runtime] val context: Json[Unit] = new Json(Codecs.unit)
    private[runtime] val id: Json[Unit]      = context
  }

  final class View[K, A] @publicInBinary private[runtime] (
    private[runtime] val view: puredomain.View[K, A],
    private[runtime] val key: Json[K],
    private[runtime] val first: K -> Option[First[K]],
    private[runtime] val group: Json[First[K]],
    private[runtime] val value: Json[A]
  ) {
    private[runtime] def name: String        = Keys.nameOf(view)
    private[runtime] def versionName: String = Keys.versionOf(view)
  }

  // A rejection is stored with the name of its type, among those that the command declares.
  final class Outcomes @publicInBinary private[runtime] (reply: Json[?], rejections: List[Rejection]) {

    // An explicit storage name can make two transaction rejections indistinguishable after compilation.
    if (rejections.sizeIs > 1) rejections.groupBy(_.name).foreach { (name, same) =>
      if (same.sizeIs > 1) throw new IllegalArgumentException(s"Several rejections would be stored as $name.")
    }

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

    // The value is an outcome of the command that declares this format, but the compiler can't tell.
    private def any(format: Json[?]): Json[Any] = format.asInstanceOf[Json[Any]]
  }

  final class Rejection @publicInBinary private[runtime] (
    private[runtime] val name: String,
    private[runtime] val is: Any -> Boolean,
    private[runtime] val format: Json[?]
  )
}
