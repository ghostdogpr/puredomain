package puredomain.runtime.internal

import scala.annotation.tailrec
import scala.collection.immutable.SeqMap
import scala.concurrent.duration.*

import puredomain.{Decider, Subscriber}
import puredomain.runtime.Store
import puredomain.runtime.Store.{Key, Schedule}
import puredomain.runtime.internal.Records.{Deadline, GiveUp, Progress}

// What a runtime does in the background for a row that is due.
private[runtime] trait Work {
  def describe: String -> String
  def run(store: Store, lease: Leases#Lease): Unit
}

// What runs a turn. `time` is that of the clock of the runtime, and `proceed` throws once the work must stop.
private[runtime] trait Running {
  def time: Long
  def proceed(): Unit
}

final private[runtime] case class Entry(id: String, text: String)

// The background work of a view, a policy or the deadlines, for one aggregate. Each instance has a row with the progress
// of the task, which says when to continue, and a group with the entries to handle. It also has a head, a row whose
// version changes each time that entries are added, so that a turn doesn't miss them when it ends.
//
// It runs with at most `Most` entries in a turn, or with one if it `isMarked`. A task that reads the history of an
// aggregate gives its name as `history`, and never adds or removes entries. `part` is what it works for, and `timeOf`
// reads when an entry was due. If it `isMarked`, each turn that ends leaves its version in a mark, so that a runtime that
// is late to read its entries doesn't take the next ones.
private[runtime] class Task(
  val part: Decider | Subscriber,
  val names: List[String],
  private val history: Option[String] = None,
  private val isMarked: Boolean = false
)(
  val describe: String -> String,
  private val timeOf: String -> Long
)(body: (Task.Turn, Leases#Lease) -> Unit)
  extends Work {
  val group: String = Keys.tasks(names)

  private val heads: String           = history.fold(Keys.deliveries(names))(Keys.contents)
  private def entriesOf(id: String)   = history.fold(Keys.work(names, id))(Keys.history(_, id))
  def headOf(id: String): Key         = Keys.of(heads, id)
  private def markOf(id: String): Key = Key(entriesOf(id), Task.Mark)

  def lagGroups: Set[String] = Set(group)

  // Wakes the task for the instance `id`, and adds `texts` unless they are those of the history. If a turn is running, it
  // sees them when it ends. `place` gives their order among the deliveries.
  def delivery(id: String, place: String, texts: Vector[String], wake: Schedule = Task.Now): Write =
    if (history.isEmpty) Task.delivery(names, id, place, texts, wake) else Write(schedule = SeqMap(Keys.of(group, id) -> wake))

  // Adds an entry after those of the instance `id`, and before those of its later events. It conflicts if others are added
  // meanwhile.
  def replay(store: Store, id: String, text: String): Write = {
    val head    = headOf(id)
    val version = store.get(Set(head)).get(head).fold(0L)(_.version)
    val last    = store.list(entriesOf(id), None, isReversed = true, limit = 1).headOption.filter(_._1 != Task.Mark)
    Write(expect = Map(head -> version)) ++
      delivery(id, Keys.entry(last.fold(0L)((id, _) => Keys.versionIn(id)), version + 1), Vector(text))
  }

  def run(store: Store, lease: Leases#Lease): Unit = {
    val claim = lease.claim
    val head  = Key(heads, claim.key.id)
    val id    = if (Keys.isHash(claim.key)) store.get(Set(head)).get(head).fold("")(_.text) else claim.key.id
    turn(store, claim, id, if (isMarked) 1 else Task.Most, lease, isPeek = false).foreach(body(_, lease))
  }

  // The turn for the instance `id`, without taking the task. Another runtime can do the same work at the same time, and
  // one of the two then conflicts.
  @tailrec final def peek(store: Store, id: String, limit: Int, running: Running): Task.Turn = {
    val key   = Keys.of(group, id)
    val claim = store.get(Set(key)).get(key).fold(Claim(key, 0L, ""))(row => Claim(key, row.version, row.text))
    turn(store, claim, id, limit, running, isPeek = true) match {
      case Some(turn) => turn
      case None       => peek(store, id, limit, running)
    }
  }

  def withoutEntries(store: Store, ids: Vector[String]): Set[String] = {
    val rows = store.get(ids.flatMap(id => List(headOf(id), Keys.of(group, id))).toSet)
    ids.filter { id =>
      rows.get(headOf(id)).exists(head => rows.get(Keys.of(group, id)).exists(row => progressIn(row.text).position == head.version))
    }.toSet
  }

  private def progressIn(text: String): Progress = if (text.isEmpty) Progress() else Records.progress.decode(text)

  private def turn(store: Store, claim: Claim, id: String, limit: Int, running: Running, isPeek: Boolean): Option[Task.Turn] = {
    val progress        = progressIn(claim.text)
    val after           = history.map(_ => Keys.entry(progress.position))
    // Reads one more, to know whether there are others, and the mark, which comes first.
    val rows            = store.list(entriesOf(id), after, isReversed = false, limit + (if (isMarked) 2 else 1))
    running.proceed()
    val (marks, others) = rows.partition(_._1 == Task.Mark)
    val entries         = others.map((id, row) => Entry(id, row.text))
    val mark            = marks.headOption.map((_, row) => row.text.toLong)
    // Otherwise another runtime has ended this turn, so it has the task now.
    Option.when(mark.forall(_ <= claim.version))(
      Task.Turn(this, store, id, claim, mark, running, isPeek, progress, entries.take(limit), entries.lift(limit))
    )
  }
}

private[runtime] object Task {
  // How many entries a view or the deadlines handle at once.
  val Most = 100
  // A turn reads at most two more.
  val All  = Int.MaxValue - 2

  // Comes before the entries.
  private val Mark = "#mark"

  val Now: Schedule = Schedule.Wake(Duration.Zero)

  def delivery(names: List[String], id: String, place: String, texts: Vector[String], wake: Schedule = Now): Write = {
    val group   = Keys.work(names, id)
    val entries = texts.iterator.zipWithIndex.map((text, i) => Key(group, Keys.part(place, i)) -> text)
    Write(put = entries.toMap + (Keys.of(Keys.deliveries(names), id) -> id), schedule = SeqMap(Keys.of(Keys.tasks(names), id) -> wake))
  }

  // Limited to what a FiniteDuration can hold, about 292 years. A task that wakes too soon waits again.
  def delay(millis: Long): FiniteDuration = {
    val limit = Long.MaxValue.nanos.toMillis
    millis.max(-limit).min(limit).millis
  }

  // The work that a task does for one claim on the instance `id`, or without a claim if it `isPeek`, on the first entries
  // that it hasn't handled. Each of its writes conflicts once another runtime has taken the task. `mark` is the version that
  // the row of the task had once its last turn ended, and `rest` the first of the entries that it leaves, if there are any.
  final case class Turn(
    task: Task,
    store: Store,
    id: String,
    claim: Claim,
    mark: Option[Long],
    running: Running,
    isPeek: Boolean,
    progress: Progress,
    entries: Vector[Entry],
    rest: Option[Entry]
  ) {
    def isLast: Boolean = rest.isEmpty

    // Whether nobody has taken the task between its last turn and this one, as after a crash or for a retry. A new row has
    // the version 1.
    def isFirst: Boolean = claim.version == mark.getOrElse(1L) + 1

    // Completes `entries`, then continues at once if `rest` comes after them, or else with the first of `deadlines`.
    // Without `rest`, it conflicts if entries were added after the last ones.
    def completion(deadlines: Vector[Deadline] = Vector.empty): Write = {
      // Each delivery added 1 to the version of the head.
      val end      =
        if (task.history.isEmpty) progress.position + entries.count(entry => Keys.isFirst(entry.id))
        else entries.lastOption.fold(progress.position)(last => Keys.versionIn(last.id))
      val schedule = rest match {
        // Its caller goes on. The task may not be due, and would then seem as late as an old event of a history.
        case Some(_) if isPeek => Schedule.Hold(Duration.Zero)
        // The clock of the node that emitted an event can be ahead.
        case Some(entry)       => Schedule.Set(Some(Task.delay((task.timeOf(entry.text) - running.time).min(0L))))
        case None              => Schedule.Set(deadlines.map(_.due).minOption.map(due => Task.delay(due - running.time)))
      }
      Write(
        expect = Option.when(rest.isEmpty && end > 0)(task.headOf(id) -> end).toMap,
        put = Option.when(task.isMarked)(task.markOf(id) -> s"${claim.version + 1}").toMap,
        remove = if (task.history.isEmpty) entries.map(entry => Key(task.entriesOf(id), entry.id)).toSet else Set.empty
      ) ++ save(Progress(end, deadlines = deadlines), schedule)
    }

    // If entries were added after its own ones meanwhile, it continues at once with them. If anything else conflicts, it
    // releases the task and returns false.
    def finish(deadlines: Vector[Deadline] = Vector.empty, others: Write = Write.Nothing): Boolean = {
      val isDone = (others ++ completion(deadlines)).saveTo(store) || isLast && {
        running.proceed()
        val last  = entries.lastOption.fold(task.history.fold(Task.Mark)(_ => Keys.entry(progress.position)))(_.id)
        val added = store.list(task.entriesOf(id), Some(last), isReversed = false, limit = 1).headOption.map((id, row) => Entry(id, row.text))
        added.nonEmpty && (others ++ copy(rest = added, isPeek = false).completion(deadlines)).saveTo(store)
      }
      if (!isDone) release()
      isDone
    }

    def giveUp(lease: Leases#Lease, attempts: Int, error: String): Option[Turn] = {
      val next = progress.copy(failures = 0, giveUp = Some(GiveUp(attempts, error)))
      lease.put(claim, Records.progress.encode(next)).map(claim => copy(claim = claim, progress = next))
    }

    def takeOver(lease: FiniteDuration): Option[Turn] =
      Option.when(save(progress, Schedule.Hold(lease)).saveTo(store))(copy(claim = claim.copy(version = claim.version + 1)))

    def retry(delay: FiniteDuration): Unit = save(progress.copy(failures = progress.failures + 1), Schedule.Hold(delay)).saveTo(store): Unit

    // Completes nothing, so that the task can be taken again at once.
    def release(): Unit = save(progress, Schedule.Hold(Duration.Zero)).saveTo(store): Unit

    // It always puts the progress, so that a late renewal of the lease conflicts.
    private def save(progress: Progress, schedule: Schedule): Write =
      Write.change(claim.key, claim.version, Records.progress.encode(progress)) ++ Write(schedule = SeqMap(claim.key -> schedule))
  }
}
