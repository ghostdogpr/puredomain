package puredomain.runtime.internal

import scala.collection.immutable.SeqMap
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.Success

import puredomain.Decider
import puredomain.runtime.Store
import puredomain.runtime.Store.{Key, Schedule}

// The tasks that this runtime has taken, each until it has run. Meanwhile it renews their leases, and stops a task whose
// lease it can't renew, before another runtime can take it.
final private[runtime] class Leases(
  works: Map[String, Work],
  store: Store,
  background: Background,
  clock: () -> Long,
  duration: FiniteDuration,
  isTest: Boolean
) {
  private val renewAfter = duration.toNanos / 3
  private val stopAfter  = duration.toNanos * 9 / 10
  private val tick       = duration / 50
  private var leases     = Map.empty[Key, Lease]

  // Time doesn't pass in a test, which can wait in a debugger.
  private def now: Long = if (isTest) 0L else System.nanoTime()

  private def all: Iterable[Lease] = synchronized(leases).values

  // While a task that was stopped still runs, this runtime leaves its group to the others.
  private def freeGroups: Set[String] = {
    val running = all.groupBy(_.key.group)
    works.keySet.filter(group => running.get(group).forall(tasks => tasks.size < Leases.Places && !tasks.exists(_.isLost)))
  }

  // Returns the tasks to start. A row that already runs here gets its new claim instead, unless its lease ended while the
  // store was slow to answer.
  def take(limit: Int = Leases.Places): Vector[Lease] = {
    val groups = freeGroups
    if (groups.isEmpty) Vector.empty
    else {
      val start  = now
      val claims = store.take(groups, duration, limit).map((key, row) => Claim(key, row.version, row.text))
      synchronized {
        claims.flatMap { claim =>
          leases.get(claim.key) match {
            case Some(lease) =>
              if (!lease.isOver) lease.offer(claim, start)
              None
            case None        =>
              val lease = works.get(claim.key.group).map(new Lease(_, claim, start))
              leases ++= lease.map(claim.key -> _)
              lease
          }
        }
      }
    }
  }

  // It never waits for the store, so that a call that blocks delays neither the end of a task nor the other renewals.
  def start(): Unit = background.repeat("puredomain-leases") { () =>
    Decider.attempt(all.foreach(_.renewIfDue())): Unit
    tick
  }

  // It ends at the first failure, since each write could block. The other leases then end by themselves.
  def giveBack(): Unit = Decider.attempt(all.foreach(lease => renewal(lease.claim, Duration.Zero).saveTo(store): Unit)): Unit

  // Conflicts once the turn has ended, since every write that ends a turn changes the version of the row.
  private def renewal(claim: Claim, delay: FiniteDuration): Write =
    Write(expect = Map(claim.key -> claim.version), schedule = SeqMap(claim.key -> Schedule.Hold(delay)))

  // `start` is a time before the store started the lease, so the lease never seems to end later than it does.
  final class Lease(work: Work, private var current: Claim, private var start: Long) extends Running {
    val key: Key          = current.key
    private var thread    = Option.empty[Thread]
    private var isStopped = false
    private var newer     = Option.empty[Claim]
    // The claim that a renewal is writing.
    private var pending   = Option.empty[Claim]
    private var failure   = Option.empty[Throwable]

    def time: Long = clock()

    def claim: Claim = synchronized(newer.getOrElse(current))

    def accept(): Claim = synchronized {
      current = claim
      newer = None
      current
    }

    def offer(claim: Claim, time: Long): Unit = synchronized {
      newer = Some(claim)
      restart(time)
    }

    def isLost: Boolean = synchronized(isStopped)

    private def describe: String = work.describe(key.id)

    // Runs until no other claim has come. A task that `close` interrupts stays, to be given back.
    def run(): Unit = {
      synchronized { thread = Some(Thread.currentThread()) }
      var isAgain = true
      while (isAgain)
        try {
          // Clears an interruption that a previous run may have left.
          proceed()
          work.run(store, this)
        } catch {
          case error: Throwable if !isTest =>
            if (!isLost) background.log(s"$describe failed. It is taken again in $duration.", error)
        } finally
          Leases.this.synchronized {
            isAgain = background.isRunning && synchronized(!isStopped && newer.nonEmpty)
            if (!isAgain && background.isRunning) leases -= key
          }
    }

    // Throws if the runtime is closing or if the task was stopped, even if user code or a store has swallowed the
    // interruption. It looks at the time too, since the process may have been frozen.
    def proceed(): Unit = {
      background.proceed()
      if (isOver) throw ended
    }

    def renewIfDue(): Unit = synchronized {
      val claim = this.claim
      if (!isOver && !pending.contains(claim) && now - start >= renewAfter) {
        background.fork("puredomain-renewal")(() => renew(claim))
        pending = Some(claim)
      }
    }

    private def renew(claim: Claim): Unit = {
      val time   = now
      val result = Decider.attempt(renewal(claim, duration).saveTo(store))
      synchronized {
        pending = pending.filterNot(_ == claim)
        failure = result.failed.toOption
        if (result == Success(true)) restart(time)
      }
    }

    // Puts `text` and starts a new lease, since a renewal of the current one can conflict with this write.
    def put(claim: Claim, text: String): Option[Claim] = {
      proceed()
      val time = now
      Option.when((renewal(claim, duration) ++ Write.change(key, claim.version, text)).saveTo(store)) {
        val next = Claim(key, claim.version + 1, text)
        synchronized {
          current = next
          restart(time)
        }
        next
      }
    }

    private def restart(time: Long): Unit = if (time - start > 0) start = time

    def isOver: Boolean = synchronized {
      if (!isStopped && now - start >= stopAfter) {
        isStopped = true
        thread.foreach(_.interrupt())
        val error = failure.getOrElse(ended)
        background.log(s"$describe is stopped, since its lease couldn't be renewed. It is taken again later.", error)
      }
      isStopped
    }

    private def ended = new InterruptedException("The lease has ended.")
  }
}

private object Leases {
  // How many tasks of one group run at once, and how many a step takes. A group can go over it by one step.
  private val Places = 16
}
