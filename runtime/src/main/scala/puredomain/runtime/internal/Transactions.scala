package puredomain.runtime.internal

import java.time.Instant

import scala.collection.mutable.LinkedHashMap
import scala.util.Failure

import purelogic.Abort

import puredomain.{Decider, Transaction}
import puredomain.runtime.{Formats, Store}
import puredomain.runtime.Store.Key
import puredomain.runtime.internal.Recipient.{Attempt, Members}

// Decides the commands of one transaction, on the instances that it opens.
final private[runtime] class Transactions[T <: Transaction[?]](val aggregate: T)(
  store: Store,
  protected val formats: Formats.Transaction[aggregate.Command],
  engine: Engine[?, ?],
  queues: Queues,
  clock: () -> Long
) extends Recipient(store, queues) {

  protected def show(id: Unit): String = ""

  protected def guard(id: String): Write = Write.Nothing

  protected def keysOf(id: String): Set[Key] = Set.empty

  protected def decide[E, A](id: String, request: Sent[E, A], context: Unit, last: Option[Members]): Attempt[E, A] = {
    val scope = new Scope(last)
    val reply = Decider.attempt(Abort[E, A](abort ?=> request.decision.decide(using scope, abort)))
    new Attempt(scope.members.values.toList, scope.failure.fold(reply)(Failure(_)))
  }

  final private class Scope(last: Option[Members]) extends Transaction.Scope[Any] {
    val now: Instant = Instant.ofEpochMilli(clock())
    val members      = LinkedHashMap.empty[Key, Instances[?]#Member]
    // The failure of `open`, which fails the transaction even if its command catches it.
    var failure      = Option.empty[Throwable]

    private val known = last.toList.flatten.map(member => member.key -> member).toMap

    // This is a member of these instances, whose name is in its key, but the compiler can't tell.
    def open(aggregate: Decider)(id: aggregate.Id): aggregate.RuntimeInstance = {
      failure.foreach(error => throw error)
      val instances = engine.instancesOf(aggregate)
      val text      = instances.encode(id)
      val key       = instances.keyOf(text)
      def member    = known.get(key).fold(instances.member(id, text, isLatest = last.isEmpty, now))(_.renew(now))
      try members.getOrElseUpdate(key, member).asInstanceOf[aggregate.RuntimeInstance]
      catch {
        case error: Throwable =>
          failure = Some(error)
          throw error
      }
    }
  }
}
