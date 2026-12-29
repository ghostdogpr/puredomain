package puredomain.runtime.internal

import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.duration.*
import scala.util.{Failure, Success}

import puredomain.{CallKey, Capability, Decider, Policy, Request, Retries}
import puredomain.runtime.{DeadLetter, Formats, IdReuse, StoreFailure}
import puredomain.runtime.Store.Key
import puredomain.runtime.internal.Records.{GiveUp, Job, Letter}

// Each policy handles one instance's events in order. Retries restart the job with the same keys.
final private[runtime] class Jobs[I, Ev](
  policy: Policy[?],
  source: Formats.Aggregate[?, I, ?, Ev, ?],
  engine: Engine[?, ?],
  letters: DeadLetters,
  background: Background,
  isTest: Boolean
) {
  private val name      = Keys.nameOf(policy)
  private val on        = source.handlers(policy.on)
  private val onFailure = source.handlers(policy.onFailure)

  val task: Task =
    new Task(policy, List("policy", name, source.name), isMarked = true)(
      id => s"$name's handling of an event of ${source.name} $id",
      text => Records.job.decode(text).time
    )(handle)

  def matches(event: (I, Ev)): Boolean = on.exists(_(event)(Jobs.Check))

  private def handle(turn: Task.Turn, lease: Leases#Lease): Unit =
    turn.entries.headOption.foreach { entry =>
      val job = Records.job.decode(entry.text)
      new Run(turn, lease, job, source.id.decode(turn.id), source.event.decode(job.event)).run()
    }

  final private class Run(first: Task.Turn, lease: Leases#Lease, job: Job, id: I, event: Ev) extends Policy.Job[Any] {
    private val giveUp                         = first.progress.giveUp
    private val (handlers, retries, namespace) =
      if (giveUp.isEmpty) (on, policy.retries, "on") else (onFailure, Retries.default, "onFailure")
    private val attempt                        = first.progress.failures + 1
    private val isLast                         = attempt >= retries.attempts
    private var outcomes                       = Set.empty[Key]
    private var counts                         = Map.empty[String, Int]
    // A policy can retain a callback beyond the end of the job.
    @volatile private var sender               = Option.empty[Task.Turn]
    // The failure of a send, which fails the run even if the policy catches it.
    private var unsent                         = Option.empty[IllegalStateException | StoreFailure | AssertionError]

    private[puredomain] def isOpen: Boolean = true

    def run(): Unit =
      if (giveUp.nonEmpty || !isLast) handle(first)
      else if (Decider.attempt(matches((id, event))) == Success(false)) complete(first)
      // Record the last attempt before running it so a crash cannot cause it to run twice.
      else
        first.giveUp(lease, attempt, "The last attempt was interrupted.").foreach { turn =>
          try handle(turn)
          catch {
            case error: AssertionError =>
              turn.giveUp(lease, attempt, repair(error.toString)): Unit
              throw error
          }
        }

    // A store failure leaves the job for the next lease. Even fatal errors in policy code must count as attempts or
    // later events could wait forever.
    private def handle(turn: Task.Turn): Unit = {
      sender = Some(turn)
      val handling = Decider.attempt(handlers.exists(_((id, event))(this)))
      sender = None
      lease.proceed()
      (unsent, handling) match {
        case (_, Failure(error: AssertionError)) if isTest     => throw error
        case (Some(error: (AssertionError | StoreFailure)), _) => throw error
        case (Some(error: IllegalStateException), _)           => fail(turn, error, isLast = true)
        case (None, Success(isMatched))                        => giveUp.filterNot(_ => isMatched).fold(complete(turn))(bury(turn, _))
        case (None, Failure(error))                            => fail(turn, error, isLast)
      }
    }

    private def complete(turn: Task.Turn): Unit =
      turn.finish(others = Write(remove = if (first.isFirst && !job.isReplay) outcomes else letters.outcomesOf(job))): Unit

    private def fail(turn: Task.Turn, error: Throwable, isLast: Boolean): Unit = {
      val stage = if (giveUp.isEmpty) "" else " of onFailure"
      if (!isTest) background.log(s"${task.describe(id.toString)} failed on attempt $attempt of ${retries.attempts}$stage.", error)
      if (!isLast) turn.retry(delay)
      else {
        val text = repair(error.toString)
        giveUp match {
          case Some(giveUp) => bury(turn, giveUp.copy(error = text))
          case None         => turn.giveUp(lease, attempt, text).foreach(new Run(_, lease, job, id, event).run())
        }
      }
    }

    def key: CallKey = {
      checkRunning(): Unit
      new CallKey(s"$name/${job.id}/$namespace")
    }

    def implementation[T](capability: Capability[T]): T = {
      checkRunning(): Unit
      capability.find(engine.capabilities).getOrElse {
        throw new IllegalStateException(s"$name can only call the capabilities that its header names.")
      }
    }

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = {
      val claim                = checkRunning().claim
      // The commands to each instance or transaction have their own numbers.
      def idFor(owner: String) = {
        val number  = counts.getOrElse(owner, 0) + 1
        val text    = s"$namespace/$number"
        val outcome = Key(Keys.outcomesOf(job.id), Keys.outcome(owner, text))
        counts += owner -> number
        outcomes += outcome
        Some(CommandId(text, outcome, sender = Some(claim)))
      }
      try engine.recipientOf(request.aggregate).send(request, context, idFor(_))
      catch {
        case reuse: IdReuse                         =>
          val target = s"${reuse.aggregate} ${reuse.instance}".stripTrailing
          stop(
            new IllegalStateException(
              s"Command ${reuse.id.stripPrefix(s"$namespace/")} from $name.$namespace to $target, or its context, isn't the same as on an earlier attempt. A policy " +
                "must send the same commands in the same order each time that it handles an event."
            )
          )
        case error: AssertionError if !isTest       => throw error
        case error: (StoreFailure | AssertionError) => stop(error)
        case error: InterruptedException            => stop(StoreFailure(error))
      }
    }

    private def stop(error: IllegalStateException | StoreFailure | AssertionError): Nothing = {
      unsent = Some(error)
      throw error
    }

    // User code can catch a failed send or interruption, so check again before each call or send.
    private def checkRunning(): Task.Turn = {
      val turn = sender.getOrElse {
        throw new IllegalStateException(s"$name can only call its capabilities and send commands while it handles an event.")
      }
      lease.proceed()
      unsent.foreach(error => throw error)
      turn
    }

    private def bury(turn: Task.Turn, giveUp: GiveUp): Unit = {
      val letter =
        DeadLetter(Keys.next(lease.time), name, source.name, repair(id.toString), repair(event.toString), giveUp.error, giveUp.attempts)
      letters.add(Letter(letter, job, task.group, turn.id), turn)
    }

    // Splitting a surrogate pair would make the error impossible to store and the job retry forever.
    private def repair(text: String): String = new String(text.getBytes(UTF_8), UTF_8)

    // A Long can overflow before the delay is capped.
    private def delay: FiniteDuration = Task.delay((retries.first.millis * math.pow(2, attempt - 1)).min(retries.max.millis.toDouble).toLong)
  }
}

private object Jobs {
  // Looks for the case that matches an event on the thread of the command that emits it, so nothing can block there.
  private object Check extends Policy.Job[Any] {
    private[puredomain] def isOpen: Boolean = false

    def send[E, A](request: Request[?, E, A], context: request.aggregate.Context): Either[E, A] = refuse

    def key: CallKey = refuse

    def implementation[T](capability: Capability[T]): T = refuse

    private def refuse: Nothing = throw new IllegalStateException("A guard can't call a capability or send a command.")
  }
}
