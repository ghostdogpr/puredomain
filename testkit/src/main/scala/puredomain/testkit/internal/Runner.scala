package puredomain.testkit.internal

import scala.util.{boundary, Failure, Success, Try}

import purelogic.{Abort, Reader, Writer}

import puredomain.{Decider, Request, Step}
import puredomain.internal.{Call, Deadline}

object Runner {
  // Sends one command at a time and returns nothing if it is rejected. The commands share the inputs and writers of their
  // decisions because allocating them costs more than most decisions.
  def of(aggregate: Decider): (
    aggregate.State,
    Request[aggregate.type, Any, Any],
    Call[aggregate.Context, aggregate.Id]
  ) => Option[Try[aggregate.AnyStep]] = {
    var current   = aggregate.initial
    var caller    = null: Call[aggregate.Context, aggregate.Id]
    val state     = new purelogic.State[aggregate.State] {
      def get                               = current
      def set(value: aggregate.State): Unit = current = value
    }
    val abort     = new Abort[Any] { def fail(e: Any): Nothing = throw rejection }
    val reader    = new Reader[Call[aggregate.Context, aggregate.Id]] { def read = caller }
    val events    = new Log[aggregate.Event]
    val deadlines = new Log[Deadline[aggregate.AnyCommand]]
    (from, request, call) => {
      current = from
      caller = call
      events.clear
      deadlines.clear
      Decider.attempt(request.decision.decide(using state, abort, reader, events, deadlines)) match {
        case Failure(error) => Option.when(error ne rejection)(Failure(error))
        case Success(_)     => Some(Success(new Step(from, request.command, events.snapshot, current, call)))
      }
    }
  }

  // Exploration ignores rejection details and can reject millions of commands, so reuse the same throwable.
  private val rejection: Throwable =
    try boundary.break(())(using new boundary.Label[Unit])
    catch { case break: boundary.Break[?] => break }

  final private class Log[A] extends Writer[A] {
    type Snapshot = Vector[A]
    var snapshot: Vector[A]                      = Vector.empty
    def write(a: A): Unit                        = snapshot = snapshot :+ a
    def writeAll(values: IterableOnce[A]^): Unit = snapshot = snapshot ++ values
    def rollback(to: Vector[A]): Unit            = snapshot = to
    def clear: Unit                              = snapshot = Vector.empty
  }
}
