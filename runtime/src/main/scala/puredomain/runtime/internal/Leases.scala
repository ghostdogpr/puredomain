package puredomain.runtime.internal

import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.Success

import puredomain.Decider
import puredomain.runtime.Store
import puredomain.runtime.Store.*

// The tasks that this runtime has taken, each until it has run. Meanwhile it renews their leases, and stops a policy's
// handling or a rebuild whose lease it can't renew, before another runtime can take it.
final private[runtime] class Leases(store: Store, background: Background, duration: FiniteDuration, isTest: Boolean) {
  private val renewAfter = duration.toNanos / 3
  private val stopAfter  = duration.toNanos * 9 / 10
  private val tick       = duration / 50
  private var leases     = Set.empty[Lease]

  // Time doesn't pass in a test, which can wait in a debugger.
  private def now: Long = if (isTest) 0L else System.nanoTime()

  private def all: Set[Lease] = synchronized(leases)

  // While a task that was stopped still runs, this runtime leaves it to the others.
  def places(most: Int): Int = if (all.exists(_.isLost)) 0 else most - all.size

  def take(works: Map[String, Work], limit: Int): Vector[Lease] =
    if (works.isEmpty || limit == 0) Vector.empty
    else {
      val start  = now
      val claims = store.take(works.keySet, duration, limit)
      synchronized {
        for {
          claim <- claims
          work  <- works.get(claim.key.name)
          // Another task with this key has done its work and is about to leave, unless its lease ended while the store
          // was slow to answer. It then still runs here, so it isn't started again.
          if !leases.exists(lease => lease.key == claim.key && lease.isOver)
        } yield {
          val lease = new Lease(work, claim, start)
          leases += lease
          lease
        }
      }
    }

  // It never waits for the store, so that a call that blocks delays neither the end of a task nor the other renewals.
  def start(): Unit = background.repeat("puredomain-leases") { () =>
    Decider.attempt(all.foreach(_.keep())): Unit
    tick
  }

  // It ends at the first failure, since each write could block. The other leases then end by themselves.
  def giveBack(): Unit = Decider.attempt(all.foreach(lease => store.write(renewal(lease.claim, Duration.Zero)): Unit)): Unit

  // Conflicts once the turn has ended, since every write that ends a turn changes the version of the key.
  private def renewal(claim: Claim, delay: FiniteDuration, text: Option[String] = None): Map[Key, Change] =
    Map(claim.key -> Change(expect = Some(claim.value.version), put = text, wake = Some(Wake.Set(Some(delay)))))

  // `start` is a time before the store started the lease, so the lease never seems to end later than it does.
  final class Lease(work: Work, private var current: Claim, private var start: Long) {
    val key: Key          = current.key
    private var thread    = Option.empty[Thread]
    private var isStopped = false
    // The claim that a renewal is writing.
    private var pending   = Option.empty[Claim]
    private var failure   = Option.empty[Throwable]

    def claim: Claim = synchronized(current)

    def isLost: Boolean = synchronized(isStopped)

    def describe: String = work.describe(key.id)

    // A task that `close` interrupts stays, to be given back.
    def run(): Unit =
      try {
        synchronized { thread = Some(Thread.currentThread()) }
        work.run(store, this)
      } finally if (background.isRunning) Leases.this.synchronized(leases -= this)

    // Throws if the runtime is closing or if the task was stopped, even if user code or a store has swallowed the
    // interruption. It looks at the time too, since the process may have been frozen.
    def proceed(): Unit = {
      background.proceed()
      if (isOver) throw ended
    }

    def keep(): Unit = synchronized {
      val claim = current
      if (!isOver && !pending.contains(claim) && now - start >= renewAfter) {
        background.fork("puredomain-renewal")(() => renew(claim))
        pending = Some(claim)
      }
    }

    private def renew(claim: Claim): Unit = {
      val time   = now
      val result = Decider.attempt(store.write(renewal(claim, duration)))
      synchronized {
        pending = pending.filterNot(_ == claim)
        failure = result.failed.toOption
        if (result == Success(true)) restart(time)
      }
    }

    // Puts `text` and starts a new lease, since a renewal of the current one can conflict with this write.
    def put(text: String): Option[Claim] = {
      val time = now
      Option.when(store.write(renewal(claim, duration, Some(text)))) {
        val next = Claim(key, Value(claim.value.version + 1, Some(text)))
        synchronized {
          current = next
          restart(time)
        }
        next
      }
    }

    private def restart(time: Long): Unit = if (time - start > 0) start = time

    // The other tasks aren't stopped, since their writes conflict once another runtime has taken them.
    def isOver: Boolean = synchronized {
      if (!isStopped && work.runsApart && now - start >= stopAfter) {
        isStopped = true
        thread.foreach(_.interrupt())
        val error = failure.getOrElse(ended)
        // On its own thread, since a logger can block.
        background.fork("puredomain-log") { () =>
          background.log(s"$describe is stopped, since its lease couldn't be renewed. It is taken again later.", error)
        }
      }
      isStopped
    }

    private def ended = new InterruptedException("The lease has ended.")
  }
}
