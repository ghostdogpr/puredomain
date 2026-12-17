package crucible.runtime.internal

import java.util.UUID

import scala.concurrent.duration.*
import scala.reflect.ClassTag
import scala.util.control.NonFatal

import kyo.compat.*

import crucible.{CallContext, Decider, Policy, Request}
import crucible.internal.Members
import crucible.runtime.{Formats, IdReuse, Store, StoreFailure}
import crucible.runtime.Store.*
import crucible.runtime.internal.DeadLetters.Letter
import crucible.runtime.internal.Operations.*

/**
  * Runs the jobs of `policy` for the events of `source`, each from the start after a failure or a crash, with the same
  * keys. A failed job waits for its retry with the later events of its instance parked behind it, kept in the store so that
  * they survive a restart.
  */
final private[runtime] class Jobs[C, V](
  policy: Policy[?],
  source: Formats.Aggregate[C, V, ?, ?, ?, ?],
  store: Store { type Stored = V },
  capabilities: Seq[Any],
  targets: Decider -> Instances[C, V, ?],
  letters: DeadLetters[V],
  await: Jobs.Await
) {
  import Jobs.*

  private val name    = Members.name(policy)
  private val retries = policy.retries
  private val records = store.records

  val work: Work[V] = new Work[V](queue(name, source.name))(id => s"$name's handling of an event of ${source.name} $id")(handle)

  private def parked(instance: V): Key[V] = Key(List("parked", name, source.name), instance)

  /**
    * Runs the first job of the instance of `taken`. When jobs of the instance wait for a retry, the first of them runs only
    * when its wake-up is taken, and the others wait behind it.
    */
  private def handle(taken: Claim[V]): CIO[Unit] = {
    val behind = parked(taken.id)
    stored(store)(_.get(Set(behind))).flatMap { kept =>
      runCodec((unparked(kept.get(behind)), taken.entries.partition(records.decode(_) == Record(Nil, Nil)))).flatMap {
        case ((attempts, waiting), (wakeUps, added)) =>
          val woken   = wakeUps.nonEmpty
          val pending = waiting ++ added

          // The claim of `taken` keeps other runtimes from writing the parked jobs meanwhile.
          def park(attempts: Int, jobs: Vector[V], after: Option[FiniteDuration], values: Values[V] = Values[V]()): CIO[Unit] =
            runCodec((parking(attempts, jobs), after.map(Entries(work.queue, taken.id, Vector(records.encode(Record(Nil, Nil))), _)))).flatMap {
              (parked, wake) =>
                write(taken)(
                  Batch(values.copy(put = values.put + (behind -> parked)), queues = Queues(wake.toVector, Some((taken, taken.entries.size))))
                )
            }

          def next(values: Values[V]): CIO[Unit] =
            if (waiting.isEmpty && !woken) write(taken)(Batch(values, queues = Queues(finish = Some((taken, 1)))))
            else park(0, pending.drop(1), Option.when(pending.size > 1)(Duration.Zero), values)

          pending.headOption match {
            case Some(_) if waiting.nonEmpty && !woken => park(attempts, pending, None)
            case None                                  => write(taken)(Batch(queues = Queues(finish = Some((taken, taken.entries.size)))))
            case Some(first)                           =>
              attempt(taken.id, first, attempts).flatMap {
                case Ending.Done                   => next(Values[V]())
                case Ending.Retry(attempts, after) => park(attempts, pending, Some(after))
                case Ending.Dead(letter)           => letters.adding(name, letter).flatMap(next)
              }
          }
      }
    }
  }

  private def write(taken: Claim[V])(batch: Batch[V]): CIO[Unit] = stored(store)(_.write(batch)).flatMap {
    case Result.Done => CIO.unit
    case _           => release(store)(taken)
  }

  private def attempt(instance: V, entry: V, attempts: Int): CIO[Ending[V]] =
    runCodec(records.decode(entry) match {
      case Record(List(job), List(event)) => new Run(instance, job, event, attempts, source.id.decode(instance), source.event.decode(event))
      case other                          => throw new IllegalArgumentException(s"$other isn't the job of a policy.")
    }).flatMap(_.outcome)

  final private class Run(instance: V, job: String, encoded: V, attempts: Int, id: Any, event: Any) extends Policy.Job {
    private var position = 0
    // Whether the policy can still call and send: not once the run is over, by a function that a case kept.
    private var open     = true
    // What the runtime failed with when the policy sent a command, which fails the run even if the policy caught it.
    private var unsent   = Option.empty[IdReuse | StoreFailure]

    def outcome: CIO[Ending[V]] =
      CIO
        .blocking {
          try handled(policy): Unit
          finally open = false
        }
        .fold(_ => ended(None), error => ended(Some(error)))

    // A store that fails leaves the job to be taken again, and a send that the receipt of another command refuses means
    // that the policy changed what it sends, so retrying it would change nothing.
    private def ended(thrown: Option[Throwable]): CIO[Ending[V]] = (unsent, thrown) match {
      case (Some(error: StoreFailure), _)         => CIO.fail(error)
      case (Some(error: IdReuse), _)              => CIO.value(died(error.toString, attempts + 1))
      case (None, None)                           => CIO.value(Ending.Done)
      case (None, Some(error)) if NonFatal(error) => CIO.value(failed(error))
      case (None, Some(error))                    => CIO.fail(error)
    }

    private def handled[Caps](policy: Policy[Caps]): Boolean =
      policy.on.all.filter(_.aggregate eq source.aggregate).exists { from =>
        // The id and the event are those of the aggregate of the source, but the compiler can't tell.
        from.handle((id, event).asInstanceOf[(from.aggregate.Id, from.aggregate.Event)])(policy.needs, this)
      }

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      val as = key()
      try await(targets(request.aggregate).sendFor(request, context, as))
      catch {
        case error: (IdReuse | StoreFailure) =>
          unsent = unsent.orElse(Some(error))
          throw error
      }
    }

    def capability[A](tag: ClassTag[A]): A =
      Members.find(capabilities, tag).getOrElse(throw new IllegalStateException(s"$name has no ${Members.name(tag.runtimeClass)}."))

    def call(): CallContext = new CallContext(key())

    private def key(): String = {
      if (!open) throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      position += 1
      s"$name/$job/${position - 1}"
    }

    private def failed(error: Throwable): Ending[V] = {
      val failures = attempts + 1
      if (failures >= retries.attempts) died(error.toString, failures) else Ending.Retry(failures, delay(failures))
    }

    private def died(error: String, attempts: Int): Ending[V] = Ending.Dead(
      Letter(UUID.randomUUID().toString, job, source.name, instance, encoded, id.toString, event.toString, error, attempts)
    )

    private def delay(attempts: Int): FiniteDuration = {
      val (first, max) = (retries.first.millis, retries.max.millis)
      val doublings    = (attempts - 1).min(62)
      (if (first > (max >> doublings)) max else first << doublings).millis
    }
  }

  private def parking(attempts: Int, jobs: Vector[V]): V = records.encode(Record(List(attempts.toString), jobs.toList))

  private def unparked(kept: Option[Versioned[V]]): (Int, Vector[V]) = kept.fold((0, Vector.empty)) { v =>
    records.decode(v.value) match {
      case Record(List(attempts), jobs) => (attempts.toInt, jobs.toVector)
      case other                        => throw new IllegalArgumentException(s"$other isn't the parked jobs of a policy.")
    }
  }
}

private[runtime] object Jobs {

  /**
    * How a policy's send waits for its outcome, which only the direct backend can do.
    */
  type Await = [A] => CIO[A] => A

  def queue(policy: String, aggregate: String): String = s"policy/$policy/$aggregate"

  def queued[V](store: Store { type Stored = V }, job: String, event: V): V = store.records.encode(Record(List(job), List(event)))

  enum Ending[+V] {
    case Done
    case Retry(attempts: Int, after: FiniteDuration)
    case Dead(letter: Letter[V])
  }
}
