package crucible.runtime.internal

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.concurrent.duration.*
import scala.util.{Failure, Success}

import crucible.{CallKey, Decider, Policy, Request}
import crucible.runtime.{DeadLetter, Formats, IdReuse, StoreFailure}
import crucible.runtime.internal.Records.{Job, Letter, LetterId}

/**
  * Runs the jobs of `bound`'s policy for the events of `source`, each from the start after a failure or a crash, with the same keys.
  * The later events of its instance wait until a failed job is retried.
  */
final private[runtime] class Jobs[C, Caps, I, Ev](
  bound: Policy.Bound[Caps],
  source: Formats.Aggregate[C, ?, I, ?, Ev, ?],
  engine: Engine[C, ?, ?],
  letters: DeadLetters,
  background: Background,
  isTest: Boolean
) {
  import bound.name
  private val retries  = bound.policy.retries
  private val handlers = source.handlers(bound.policy.on)

  val task: Task =
    new Task(List("policy", name, source.name), runsApart = true)(id => s"$name's handling of an event of ${source.name} $id")(handle)

  /**
    * Runs the first job that is left.
    */
  private def handle(turn: Task.Turn): Unit =
    // Without one, another runtime has run the last job since.
    turn.entries.headOption.foreach { entry =>
      val job = Records.job.decode(entry.text)
      new Run(turn, job, source.id.decode(turn.partition.id), source.event.decode(job.event)).run()
    }

  final private class Run(turn: Task.Turn, job: Job, id: I, event: Ev) extends Policy.Job {
    private val attempt  = turn.progress.failures + 1
    private var position = 0
    // Whether the policy can still call and send: not once the run is over, by a function that a case kept.
    private var open     = true
    // What the runtime failed with when the policy sent a command, which fails the run even if the policy caught it.
    private var unsent   = Option.empty[IllegalStateException | StoreFailure | AssertionError]

    // A store that fails leaves the job to be taken again, and a send that the receipt of another command refuses means
    // that the policy changed what it sends, so retrying it would change nothing. A failed assertion or a broken invariant fails
    // the test that runs the policy. A fatal error is a failure too, or the events of the instance would wait for ever.
    def run(): Unit = {
      val handling = Decider.attempt(handlers.exists(_((id, event))(bound.implementations, this)))
      open = false
      background.proceed()
      (unsent, handling) match {
        case (_, Failure(error: AssertionError)) if isTest     => throw error
        case (Some(error: (AssertionError | StoreFailure)), _) => throw error
        case (Some(error: IllegalStateException), _)           => fail(error, isLast = true)
        case (None, Success(_))                                => turn.finish()
        case (None, Failure(error))                            => fail(error, isLast = attempt >= retries.attempts)
      }
    }

    private def fail(error: Throwable, isLast: Boolean): Unit = {
      background.log(s"${task.describe(id.toString)} failed on attempt $attempt of ${retries.attempts}.", error)
      if (isLast) bury(error.toString)
      else turn.retry(delay)
    }

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      val as = CommandId(key(), refuse)
      try engine.instancesOf(request.aggregate).send(request, context, Some(as))
      catch {
        case error: AssertionError if !isTest       => throw error
        case error: (StoreFailure | AssertionError) => stop(error)
      }
    }

    private def refuse(reuse: IdReuse): Nothing = stop(
      new IllegalStateException(
        s"An earlier run sent another command, or another context, to ${reuse.aggregate} ${reuse.instance} in the same place, with the key " +
          s"${reuse.id}. A policy must send the same commands in the same order each time that it handles an event."
      )
    )

    private def stop(error: IllegalStateException | StoreFailure | AssertionError): Nothing = {
      unsent = Some(error)
      throw error
    }

    def call(): CallKey = new CallKey(key())

    // Each call and send takes a key, so none starts once the runtime is closing, even if the policy kept its interruption, nor once
    // a send has failed, since the next run may not make the same ones.
    private def key(): String = {
      if (!open) throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      background.proceed()
      unsent.foreach(error => throw error)
      position += 1
      s"$name/${job.id}/${position - 1}"
    }

    private def bury(error: String): Unit = {
      val letterId = Records.letterId.encode(LetterId(turn.partition, task.key, UUID.randomUUID().toString))
      val letter   = DeadLetter(letterId, name, source.name, repair(id.toString), repair(event.toString), repair(error), attempt)
      letters.add(Letter(letter, job), turn)
    }

    // A text that was cut in the middle of a character can't be encoded, and the job would run again for ever.
    private def repair(text: String): String = new String(text.getBytes(UTF_8), UTF_8)

    // As a Double, which can't overflow.
    private def delay: FiniteDuration = Task.delay((retries.first.millis * math.pow(2, attempt - 1)).min(retries.max.millis.toDouble).toLong)
  }
}
