package puredomain.runtime.internal

import scala.collection.immutable.SeqMap
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.Success

import puredomain.Decider
import puredomain.runtime.Store
import puredomain.runtime.Store.{Key, Schedule}

final private[runtime] class Leases(
  works: Map[String, Work],
  policies: List[(groups: Set[String], parallelism: Int)],
  store: Store,
  background: Background,
  clock: () -> Long,
  duration: FiniteDuration,
  isTest: Boolean
) {
  private val renewAfter = duration.toNanos / 3
  private val stopAfter  = duration.toNanos * 9 / 10
  private val tick       = duration / 50
  private var leases     = Set.empty[Lease]

  private def now: Long = if (isTest) 0L else System.nanoTime()

  private def all: Iterable[Lease] = synchronized(leases)

  // Taking all batches up front would leave earlier leases unused if a later `take` failed.
  def due(limit: Int = Leases.Places): Iterator[Lease] = {
    val running         = all.groupBy(_.key.group).withDefaultValue(Nil)
    val free            = works.keySet.filterNot(running(_).exists(_.isLost))
    val rooms           = policies.map((groups, parallelism) => (groups & free, parallelism - groups.iterator.map(running(_).size).sum))
    val others          = (free -- policies.flatMap(_.groups)).filter(running(_).size < Leases.Places)
    val (shared, alone) = ((others, limit) :: rooms).partition((_, room) => room >= limit)
    val takes           = (shared.flatMap((groups, _) => groups).toSet, limit) :: alone
    takes.iterator.filter((groups, room) => groups.nonEmpty && room > 0).flatMap(take)
  }

  // If a lease expires during `store.take`, the store can return a key whose task is still running.
  private def take(groups: Set[String], limit: Int): Vector[Lease] = {
    val start  = now
    val claims = store.take(groups, duration, limit)
    synchronized {
      val lost  = leases.filter(_.isOver).map(_.key)
      val tasks = for {
        (key, row) <- claims if !lost(key)
        work       <- works.get(key.group)
      } yield new Lease(work, Claim(key, row.version, row.text), start)
      leases ++= tasks
      tasks
    }
  }

  def start(): Unit = background.repeat("puredomain-leases") { () =>
    Decider.attempt(all.foreach(_.renewIfDue())): Unit
    tick
  }

  def giveBack(): Unit = Decider.attempt(all.foreach(_.giveBack())): Unit

  private def renewal(claim: Claim, delay: FiniteDuration): Write =
    Write(expect = Map(claim.key -> claim.version), schedule = SeqMap(claim.key -> Schedule.Hold(delay)))

  // Measure from before the store call so its latency cannot extend the lease locally.
  final class Lease(work: Work, private var current: Claim, private var start: Long) extends Running {
    val key: Key          = current.key
    private var thread    = Option.empty[Thread]
    private var isStopped = false
    private var pending   = Option.empty[Claim]
    private var failure   = Option.empty[Throwable]

    def time: Long = clock()

    def claim: Claim = synchronized(current)

    def isLost: Boolean = synchronized(isStopped)

    private def describe: String = work.describe(key.id)

    def giveBack(): Unit = renewal(claim, Duration.Zero).saveTo(store): Unit

    // A lease stays when `close` interrupts its task, so that `giveBack` can release it.
    def run(): Unit = {
      synchronized { thread = Some(Thread.currentThread()) }
      try {
        proceed()
        work.run(store, this)
      } catch {
        case error: Throwable if !isTest =>
          if (!isLost) background.log(s"$describe failed. It is taken again in $duration.", error)
        case error: Throwable            =>
          giveBack()
          throw error
      } finally Leases.this.synchronized(if (background.isRunning) leases -= this)
    }

    // After a pause, the process may resume with expired leases before any interrupt.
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

    // Changing the version can cause a pending renewal to fail.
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
  private val Places = 16
}
