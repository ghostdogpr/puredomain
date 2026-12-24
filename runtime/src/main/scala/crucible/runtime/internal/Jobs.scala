package crucible.runtime.internal

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import crucible.{CallKey, Decider, Policy, Request, Retries}
import crucible.runtime.{DeadLetter, Formats, IdReuse, StoreFailure}
import crucible.runtime.Store.Claim
import crucible.runtime.internal.Records.{GiveUp, Job, Letter, Progress}

// Handles the events of one aggregate for one policy. After a failure or a crash, a job runs again from the start with
// the same keys, and the later events of the same instance wait for it.
final private[runtime] class Jobs[Caps, I, Ev](
  bound: Policy.Bound[Caps],
  source: Formats.Aggregate[?, I, ?, Ev, ?],
  engine: Engine[?, ?],
  letters: DeadLetters,
  background: Background,
  lease: FiniteDuration,
  isTest: Boolean
) {
  import bound.name
  private val on        = source.handlers(bound.policy.on)
  private val onFailure = source.handlers(bound.policy.onFailure)

  val task: Task =
    new Task(List("policy", name, source.name), runsApart = true)(id => s"$name's handling of an event of ${source.name} $id")(handle)

  private def handle(turn: Task.Turn): Unit =
    // There is none if another runtime has just done the last job.
    turn.entries.headOption.foreach { entry =>
      val job = Records.job.decode(entry.text)
      new Run(turn.progress, job, source.id.decode(turn.id), source.event.decode(job.event)).run(turn)
    }

  final private class Run(progress: Progress, job: Job, id: I, event: Ev) extends Policy.Job {
    private val giveUp                    = progress.giveUp
    private val (handlers, retries, keys) =
      if (giveUp.isEmpty) (on, bound.policy.retries, job.id) else (onFailure, Retries.default, s"${job.id}/failure")
    private val attempt                   = progress.failures + 1
    private val isLast                    = attempt >= retries.attempts
    private var position                  = 0
    // The claim of its task. Empty once the run is over, since a case can keep a function that calls or sends later.
    @volatile private var sender          = Option.empty[Claim]
    // The failure of a send, which fails the run even if the policy catches it.
    private var unsent                    = Option.empty[IllegalStateException | StoreFailure | AssertionError]

    private[crucible] def isOpen: Boolean = sender.nonEmpty

    def run(turn: Task.Turn): Unit =
      if (giveUp.nonEmpty || !isLast) handle(turn)
      else if (tryCases() == Success(false)) turn.finish(): Unit
      // It gives up before its last attempt, so that this attempt never runs twice, even after a crash.
      else turn.giveUp(attempt, "The last attempt was interrupted.", lease).foreach(handle)

    private def tryCases(): Try[Boolean] = Decider.attempt(handlers.exists(_((id, event))(bound.implementations, this)))

    // When the store fails, the exception leaves the job to its lease, and it is taken again. When a send is refused
    // because an earlier run sent another command, the policy gives up at once, since trying again changes nothing. In
    // a test, a failed assertion reaches the caller. Any other failure is retried, even a fatal error, or the later
    // events of the instance would wait forever.
    private def handle(turn: Task.Turn): Unit = {
      sender = Some(turn.claim)
      val handling = tryCases()
      sender = None
      background.proceed()
      (unsent, handling) match {
        case (_, Failure(error: AssertionError)) if isTest     => throw error
        case (Some(error: (AssertionError | StoreFailure)), _) => throw error
        case (Some(error: IllegalStateException), _)           => fail(turn, error, isLast = true)
        case (None, Success(isMatched))                        => giveUp.filterNot(_ => isMatched).fold(turn.finish(): Unit)(bury(turn, _))
        case (None, Failure(error))                            => fail(turn, error, isLast)
      }
    }

    private def fail(turn: Task.Turn, error: Throwable, isLast: Boolean): Unit = {
      val stage = if (giveUp.isEmpty) "" else " of onFailure"
      if (!isTest) background.log(s"${task.describe(id.toString)} failed on attempt $attempt of ${retries.attempts}$stage.", error)
      if (!isLast) turn.retry(delay)
      else {
        val text = repair(error.toString)
        giveUp match {
          case Some(giveUp) => bury(turn, giveUp.copy(error = text))
          case None         => turn.giveUp(attempt, text, lease).foreach(next => new Run(next.progress, job, id, event).run(next))
        }
      }
    }

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      val as = nextId()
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

    def call(): CallKey = new CallKey(nextId().text)

    // No call or send starts once the runtime is closing, even if the policy caught the interruption. None starts after
    // a failed send either, since the next run may not make the same ones.
    private def nextId(): CommandId[Nothing] = {
      val claim = sender.getOrElse {
        throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      }
      background.proceed()
      unsent.foreach(error => throw error)
      position += 1
      CommandId(s"$name/$keys/${position - 1}", refuse, Some(claim))
    }

    private def bury(turn: Task.Turn, giveUp: GiveUp): Unit = {
      val letter =
        DeadLetter(UUID.randomUUID().toString, name, source.name, repair(id.toString), repair(event.toString), giveUp.error, giveUp.attempts)
      letters.add(Letter(letter, job, turn.claim.key), turn)
    }

    // A string that is cut in the middle of a character can't be encoded, and the job would then run again forever.
    private def repair(text: String): String = new String(text.getBytes(UTF_8), UTF_8)

    // A Double, since a Long could overflow before the maximum applies.
    private def delay: FiniteDuration = Task.delay((retries.first.millis * math.pow(2, attempt - 1)).min(retries.max.millis.toDouble).toLong)
  }
}
