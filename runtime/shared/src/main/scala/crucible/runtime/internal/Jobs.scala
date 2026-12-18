package crucible.runtime.internal

import java.util.UUID

import scala.concurrent.duration.*
import scala.util.control.NonFatal

import kyo.compat.*

import crucible.{CallKey, Decider, Policy, Request}
import crucible.internal.Members
import crucible.runtime.{Formats, IdReuse, Store, StoreFailure}
import crucible.runtime.Store.*
import crucible.runtime.internal.DeadLetters.Letter
import crucible.runtime.internal.Operations.*

/**
  * Runs the jobs of `bound`'s policy for the events of `source`, each from the start after a failure or a crash, with the
  * same keys. A failed job keeps its place in the queue, before the later events of its instance, with the number of its
  * failures, until its retry.
  */
final private[runtime] class Jobs[C, V](
  bound: Policy.Bound[?],
  source: Formats.Aggregate[C, V, ?, ?, ?, ?],
  store: Store { type Stored = V },
  targets: Decider -> Instances[C, V, ?],
  letters: DeadLetters[V]
) {
  import Jobs.*

  private val name    = Members.name(bound.policy)
  private val retries = bound.policy.retries
  private val records = store.records

  val work: Work[V] = new Work[V](queue(name, source.name))(id => s"$name's handling of an event of ${source.name} $id")(handle)

  /**
    * Runs the first job of the instance of `taken`.
    */
  private def handle(taken: Claim[V]): CIO[Unit] = taken.entries.headOption match {
    case None        => release(store)(taken)
    case Some(first) =>
      runCodec(records.decode(first) match {
        case Record(List(job, attempts), List(event)) =>
          new Run(taken, job, event, attempts.toInt + 1, source.id.decode(taken.id), source.event.decode(event))
        case other                                    => throw new IllegalArgumentException(s"$other isn't the job of a policy.")
      }).flatMap(_.outcome)
  }

  final private class Run(taken: Claim[V], job: String, encoded: V, attempt: Int, id: Any, event: Any) extends Policy.Job {
    private var position = 0
    // Whether the policy can still call and send: not once the run is over, by a function that a case kept.
    private var open     = true
    // What the runtime failed with when the policy sent a command, which fails the run even if the policy caught it.
    private var unsent   = Option.empty[IdReuse | StoreFailure]

    def outcome: CIO[Unit] =
      Bridge { () =>
        try handleEvent(bound): Unit
        finally open = false
      }.fold(_ => ending(None), error => ending(Some(error)))

    // A store that fails leaves the job to be taken again, and a send that the receipt of another command refuses means
    // that the policy changed what it sends, so retrying it would change nothing.
    private def ending(thrown: Option[Throwable]): CIO[Unit] = (unsent, thrown) match {
      case (Some(error: StoreFailure), _)         => CIO.fail(error)
      case (Some(error: IdReuse), _)              => dead(error.toString)
      case (None, None)                           => finish(Finish.Remove(taken, 1))
      case (None, Some(error)) if NonFatal(error) =>
        if (attempt >= retries.attempts) dead(error.toString)
        else runCodec(Finish.Replace(taken, jobEntry(store, job, attempt, encoded), delay)).flatMap(finish)
      case (None, Some(error))                    => CIO.fail(error)
    }

    private def handleEvent[Caps](bound: Policy.Bound[Caps]): Boolean =
      bound.policy.on.all.filter(_.aggregate eq source.aggregate).exists { from =>
        // The id and the event are those of the aggregate of the source, but the compiler can't tell.
        from.handle((id, event).asInstanceOf[(from.aggregate.Id, from.aggregate.Event)])(bound.implementations, this)
      }

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      val as = key()
      try Bridge.run(targets(request.aggregate).sendFor(request, context, as))
      catch {
        case error: (IdReuse | StoreFailure) =>
          unsent = unsent.orElse(Some(error))
          throw error
      }
    }

    def call(): CallKey = new CallKey(key())

    private def key(): String = {
      if (!open) throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      position += 1
      s"$name/$job/${position - 1}"
    }

    private def dead(error: String): CIO[Unit] = {
      val letter = Letter(UUID.randomUUID().toString, job, source.name, taken.id, encoded, id.toString, event.toString, error, attempt)
      letters.add(name, letter, Queues(finish = Some(Finish.Remove(taken, 1)))).flatMap(added => if (added) CIO.unit else release(store)(taken))
    }

    private def finish(finish: Finish[V]): CIO[Unit] = useStore(store)(_.write(Batch(queues = Queues(finish = Some(finish))))).flatMap {
      case Result.Done => CIO.unit
      case _           => release(store)(taken)
    }

    private def delay: FiniteDuration = {
      val (first, max) = (retries.first.millis, retries.max.millis)
      val doublings    = (attempt - 1).min(62)
      (if (first > (max >> doublings)) max else first << doublings).millis
    }
  }
}

private[runtime] object Jobs {

  def queue(policy: String, aggregate: String): String = s"policy/$policy/$aggregate"

  /**
    * The entry of the job `job` for `event`, which failed `attempts` times.
    */
  def jobEntry[V](store: Store { type Stored = V }, job: String, attempts: Int, event: V): V =
    store.records.encode(Record(List(job, attempts.toString), List(event)))
}
