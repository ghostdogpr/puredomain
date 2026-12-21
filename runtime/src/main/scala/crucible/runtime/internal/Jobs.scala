package crucible.runtime.internal

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.concurrent.duration.*
import scala.util.{Failure, Success}

import crucible.{CallKey, Decider, Policy, Request}
import crucible.runtime.{DeadLetter, Formats, IdReuse, StoreFailure}
import crucible.runtime.internal.Records.{Job, Letter}

// Handles the events of one aggregate for one policy. After a failure or a crash, a job runs again from the start with
// the same keys, and the later events of the same instance wait for it.
final private[runtime] class Jobs[Caps, I, Ev](
  bound: Policy.Bound[Caps],
  source: Formats.Aggregate[?, I, ?, Ev, ?],
  engine: Engine[?, ?],
  letters: DeadLetters,
  background: Background,
  isTest: Boolean
) {
  import bound.name
  private val retries  = bound.policy.retries
  private val handlers = source.handlers(bound.policy.on)

  val task: Task =
    new Task(List("policy", name, source.name), runsApart = true)(id => s"$name's handling of an event of ${source.name} $id")(handle)

  private def handle(turn: Task.Turn): Unit =
    // There is none if another runtime has just done the last job.
    turn.entries.headOption.foreach { entry =>
      val job = Records.job.decode(entry.text)
      new Run(turn, job, source.id.decode(turn.id), source.event.decode(job.event)).run()
    }

  final private class Run(turn: Task.Turn, job: Job, id: I, event: Ev) extends Policy.Job {
    private val attempt  = turn.progress.failures + 1
    private var position = 0
    // Becomes false once the run is over, since a case can keep a function that calls or sends later.
    private var open     = true
    // The failure of a send, which fails the run even if the policy catches it.
    private var unsent   = Option.empty[IllegalStateException | StoreFailure | AssertionError]

    // When the store fails, the exception leaves the job to its lease, and it is taken again. When a send is refused
    // because an earlier run sent another command, the event is a dead letter at once, since trying again changes
    // nothing. In a test, a failed assertion reaches the caller. Any other failure is retried, even a fatal error, or
    // the later events of the instance would wait forever.
    def run(): Unit = {
      val handling = Decider.attempt(handlers.exists(_((id, event))(bound.implementations, this)))
      open = false
      background.proceed()
      (unsent, handling) match {
        case (_, Failure(error: AssertionError)) if isTest     => throw error
        case (Some(error: (AssertionError | StoreFailure)), _) => throw error
        case (Some(error: IllegalStateException), _)           => fail(error, isLast = true)
        case (None, Success(_))                                => turn.finish(): Unit
        case (None, Failure(error))                            => fail(error, isLast = attempt >= retries.attempts)
      }
    }

    private def fail(error: Throwable, isLast: Boolean): Unit = {
      if (!isTest) background.log(s"${task.describe(id.toString)} failed on attempt $attempt of ${retries.attempts}.", error)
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

    // No call or send starts once the runtime is closing, even if the policy caught the interruption. None starts after
    // a failed send either, since the next run may not make the same ones.
    private def key(): String = {
      if (!open) throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      background.proceed()
      unsent.foreach(error => throw error)
      position += 1
      s"$name/${job.id}/${position - 1}"
    }

    private def bury(error: String): Unit = {
      val letter =
        DeadLetter(UUID.randomUUID().toString, name, source.name, repair(id.toString), repair(event.toString), repair(error), attempt)
      letters.add(Letter(letter, job, turn.claim.key), turn)
    }

    // A string that is cut in the middle of a character can't be encoded, and the job would then run again forever.
    private def repair(text: String): String = new String(text.getBytes(UTF_8), UTF_8)

    // A Double, since a Long could overflow before the maximum applies.
    private def delay: FiniteDuration = Task.delay((retries.first.millis * math.pow(2, attempt - 1)).min(retries.max.millis.toDouble).toLong)
  }
}
