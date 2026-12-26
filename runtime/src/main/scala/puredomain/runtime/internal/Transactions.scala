package puredomain.runtime.internal

import java.time.Instant

import scala.collection.mutable.LinkedHashMap
import scala.util.Failure

import purelogic.Abort

import puredomain.{Decider, Transaction}
import puredomain.runtime.{Formats, Store}
import puredomain.runtime.Store.Key
import puredomain.runtime.internal.Recipient.Attempt

// Decides the commands of one transaction, on the instances that it opens.
final private[runtime] class Transactions[T <: Transaction[?]](val aggregate: T)(
  store: Store,
  protected val formats: Formats.Transaction[aggregate.Command],
  engine: Engine[?, ?],
  queues: Queues,
  clock: () -> Long
) extends Recipient(store, queues) {

  def show(id: Unit): String = ""

  protected def keysOf[E, A](id: String, request: Sent[E, A], context: Unit): Set[Key] =
    decide(id, request, context, isLatest = false).members.map(_.key).toSet

  protected def decide[E, A](id: String, request: Sent[E, A], context: Unit, isLatest: Boolean): Attempt[E, A] = {
    val scope = new Scope(isLatest)
    val reply = Decider.attempt(Abort[E, A](abort ?=> request.decision.decide(using scope, abort)))
    scope.failure.fold(reply)(Failure(_)) match {
      case Failure(error: InterruptedException) => throw error
      case result                               => new Attempt(scope.members.values.toList, result)
    }
  }

  final private class Scope(isLatest: Boolean) extends Transaction.Scope[Any] {
    val now: Instant = Instant.ofEpochMilli(clock())
    val members      = LinkedHashMap.empty[Key, Instances[?]#Member]
    // The failure of `open`, which fails the transaction even if its command catches it.
    var failure      = Option.empty[Throwable]

    // This is a member of these instances, whose name is in its key, but the compiler can't tell.
    def open(aggregate: Decider)(id: aggregate.Id): aggregate.RuntimeInstance = {
      failure.foreach(error => throw error)
      val instances = engine.instancesOf(aggregate)
      val key       = instances.keyOf(id)
      try members.getOrElseUpdate(key, instances.member(id, key, isLatest, now)).asInstanceOf[aggregate.RuntimeInstance]
      catch {
        case error: Throwable =>
          failure = Some(error)
          throw error
      }
    }
  }
}
