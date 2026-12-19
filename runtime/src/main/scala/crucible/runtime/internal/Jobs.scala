package crucible.runtime.internal

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.concurrent.duration.*
import scala.util.control.NonFatal

import crucible.{CallKey, Policy, Request}
import crucible.internal.Members
import crucible.runtime.{DeadLetter, Formats, IdReuse, StoreFailure}
import crucible.runtime.internal.Records.{Job, Letter, LetterId}

/**
  * Runs the jobs of `bound`'s policy for the events of `source`, each from the start after a failure or a crash, with the
  * same keys. The later events of its instance wait until a failed job is retried.
  */
final private[runtime] class Jobs[C](
  bound: Policy.Bound[?],
  source: Formats.Aggregate[C, ?, ?, ?, ?, ?],
  targets: List[Instances[C, ?]],
  letters: DeadLetters,
  background: Background,
  isTest: Boolean
) {
  private val name    = Members.name(bound.policy)
  private val retries = bound.policy.retries

  val task: Task =
    new Task(Jobs.taskName(name, source.name), runsApart = true)(id => s"$name's handling of an event of ${source.name} $id")(handle)

  /**
    * Runs the first job that is left.
    */
  private def handle(turn: Task.Turn): Unit =
    turn.entries.headOption match {
      case Some(entry) =>
        val job = Records.job.decode(entry.text)
        new Run(turn, job, source.id.decode(turn.partition.id), source.event.decode(job.event)).run()
      case None        => turn.finish()
    }

  final private class Run(turn: Task.Turn, job: Job, id: Any, event: Any) extends Policy.Job {
    private val attempt  = turn.progress.failures + 1
    private var position = 0
    // Whether the policy can still call and send: not once the run is over, by a function that a case kept.
    private var open     = true
    // What the runtime failed with when the policy sent a command, which fails the run even if the policy caught it.
    private var unsent   = Option.empty[IdReuse | StoreFailure | AssertionError]

    def run(): Unit = {
      val thrown =
        try {
          handleEvent(bound): Unit
          None
        } catch { case error: Throwable => Some(error) }
        finally open = false
      background.proceed()
      ending(thrown)
    }

    // A store that fails leaves the job to be taken again, and a send that the receipt of another command refuses means
    // that the policy changed what it sends, so retrying it would change nothing. A failed assertion or a broken invariant fails
    // the test that runs the policy.
    private def ending(thrown: Option[Throwable]): Unit = (unsent, thrown) match {
      case (_, Some(error: AssertionError)) if isTest        => throw error
      case (Some(error: (AssertionError | StoreFailure)), _) => throw error
      case (Some(error: IdReuse), _)                         => fail(error, isLast = true)
      case (None, None)                                      => turn.finish()
      case (None, Some(error)) if NonFatal(error)            => fail(error, isLast = attempt >= retries.attempts)
      case (None, Some(error))                               => throw error
    }

    private def fail(error: Throwable, isLast: Boolean): Unit = {
      background.log(s"${task.describe(id.toString)} failed on attempt $attempt of ${retries.attempts}.", error)
      if (isLast) bury(error.toString)
      else turn.retry(delay)
    }

    private def handleEvent[Caps](bound: Policy.Bound[Caps]): Boolean =
      bound.policy.on.all.filter(_.aggregate eq source.aggregate).exists { from =>
        // The id and the event are those of the aggregate of the source, but the compiler can't tell.
        from.handle((id, event).asInstanceOf[(from.aggregate.Id, from.aggregate.Event)])(bound.implementations, this)
      }

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      val as = key()
      try Engine.instancesOf(targets, request.aggregate).send(request.id, request.command, context, Some(as))(request.decide)
      catch {
        case error: (IdReuse | StoreFailure) =>
          unsent = unsent.orElse(Some(error))
          throw error
        case error: AssertionError if isTest =>
          unsent = Some(error)
          throw error
      }
    }

    def call(): CallKey = new CallKey(key())

    // Each call and send takes a key, so none starts once the runtime is closing, even if the policy kept its interruption.
    private def key(): String = {
      if (!open) throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      background.proceed()
      position += 1
      s"$name/${job.id}/${position - 1}"
    }

    private def bury(error: String): Unit = {
      val letterId = Records.letterId.encode(LetterId(turn.partition, UUID.randomUUID().toString))
      val letter   = DeadLetter(letterId, name, source.name, repair(id.toString), repair(event.toString), repair(error), attempt)
      letters.add(Letter(letter, job), turn)
    }

    // A text that was cut in the middle of a character can't be encoded, and the job would run again for ever.
    private def repair(text: String): String = new String(text.getBytes(UTF_8), UTF_8)

    private def delay: FiniteDuration = {
      val (first, max) = (retries.first.millis, retries.max.millis)
      val doublings    = (attempt - 1).min(62)
      (if (first > (max >> doublings)) max else first << doublings).millis
    }
  }
}

private[runtime] object Jobs {

  def taskName(policy: String, aggregate: String): String = s"policy/$policy/$aggregate"
}
