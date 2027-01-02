package puredomain.runtime.internal

import scala.annotation.tailrec
import scala.collection.immutable.SeqMap
import scala.concurrent.duration.*

import puredomain.Decider
import puredomain.runtime.{Formats, Store}
import puredomain.runtime.Store.{Key, Row, Schedule}
import puredomain.runtime.internal.Records.{Addition, Batch, Before, Content, PassProgress}

final private[runtime] class Rebuild(store: Store, name: String, source: Formats.Aggregate[?, ?, ?, ?, ?], task: Task, unfilled: Option[String])(
  finish: Task.Turn -> Boolean
) extends Work {
  private val aggregate        = source.name
  private val hasStates        = source.evolution.isEmpty
  private val instances        = if (hasStates) Keys.instances(aggregate) else Keys.contents(aggregate)
  private val additions        = Keys.additions(aggregate)
  private val first            = keyOf("first")
  // Older nodes do not wake this view during deployment. A second pass an hour later picks up their changes.
  private val second           = keyOf("second")
  @volatile private var isDone = false

  val passes: List[(String, Work)] = List(first.group -> this, second.group -> this)

  def describe: String -> String = _ => s"Filling $name from $aggregate"

  def isOver: Boolean = {
    if (!isDone) isDone = firstProgress.exists(_.isOver)
    isDone
  }

  def refusal: Option[String] =
    unfilled.filter(_ => hasStates && firstProgress.isEmpty && hasInstances && firstProgress.isEmpty).map { view =>
      s"$view is new and reads $aggregate, which already has instances but keeps no history.\n" +
        s"Add a fill to $view that says what they give."
    }

  private def hasInstances: Boolean = store.list(instances, None, isReversed = false, limit = 1).nonEmpty

  @tailrec def start(time: Long): Unit = {
    val saved = store.get(Set(first, additions))
    if (!saved.contains(first)) {
      // With nothing to fill, the task of the view folds the first events. A test then sees its failures.
      val isEmpty  = !hasInstances
      val passes   = Write(schedule = SeqMap(second -> Schedule.Set(Some(1.hour))) ++ Option.when(!isEmpty)(first -> Schedule.Set(Some(Duration.Zero))))
      val texts    = put(first, 0L, PassProgress(None, isOver = isEmpty)) ++ put(second, 0L, PassProgress(None, isOver = false))
      val addition = if (hasStates) changeAdditions(saved)(_ :+ Addition(task.names, time)) else Write.Nothing
      if (!(texts ++ passes ++ addition).saveTo(store)) start(time)
    }
  }

  def run(store: Store, lease: Leases#Lease): Unit = {
    val claim   = lease.claim
    // Scan newest first so new instances cannot prolong the scan indefinitely.
    val lines   =
      store.list(instances, Records.pass.decode(claim.text).last, isReversed = true, Task.Most).map((rank, row) => (Ranks.toSaved(rank), row))
    val done    = if (lines.isEmpty) Set.empty[String] else task.withoutEntries(store, lines.map(_._2.text))
    lease.proceed()
    lines.foreach((rank, row) => if (!done(row.text)) foldOne(row.text, rank, lease))
    val isOver  = lines.size < Task.Most
    val removal =
      if (isOver && hasStates && claim.key == second) changeAdditions(store.get(Set(additions)))(_.filterNot(_.task == task.names))
      else Write.Nothing
    val end     = put(claim.key, claim.version, PassProgress(lines.lastOption.map(_._1), isOver)) ++
      Write(schedule = SeqMap(claim.key -> Schedule.Set(Option.when(!isOver)(Duration.Zero))))
    (end ++ removal).saveTo(store): Unit
  }

  private def foldOne(id: String, rank: String, lease: Leases#Lease): Unit =
    Decider
      .attempt(if (hasStates) fillAll(id, Some(rank), lease) else foldAll(id, lease))
      .fold(error => throw new IllegalStateException(s"${describe(id)} $id failed.", error), identity)

  // If there are no entries, add one with the state needed for the fill. Rewriting the state forces nodes with
  // cached copies to learn about the new view or index on their next write.
  @tailrec def fillAll(id: String, rank: Option[String], running: Running): Unit = {
    val (state, head) = (Keys.of(source.content, id), task.headOf(id))
    val saved         = store.get(Set(state, head))
    val delivery      = for {
      row     <- saved.get(state) if !saved.contains(head)
      content <- Content.in(row.text)
      place    = content.rank.orElse(rank).getOrElse(Ranks.ofState(running.time, id))
      batch    = Records.batch.encode(Batch(running.time, Vector.empty, Some(Before(place, content.json))))
    } yield Write
      .change(state, row.version, content.copy(rank = Some(place)).text) ++ task.delivery(id, Keys.entry(row.version + 1), Vector(batch)) ++
      Write(put = if (content.rank.isEmpty) Map(Key(Keys.instances(aggregate), place) -> id) else Map.empty)
    running.proceed()
    if (delivery.forall(_.saveTo(store))) foldAll(id, running) else fillAll(id, rank, running)
  }

  @tailrec def foldAll(id: String, running: Running): Unit = {
    val turn = task.peek(store, id, Task.Most, running)
    if (turn.entries.nonEmpty && !(finish(turn) && turn.isLast)) foldAll(id, running)
  }

  private def changeAdditions(saved: Map[Key, Row])(change: List[Addition] => List[Addition]): Write = {
    val last = saved.get(additions)
    Write.change(
      additions,
      last.fold(0L)(_.version),
      Records.additions.encode(change(last.fold(Nil)(row => Records.additions.decode(row.text))))
    )
  }

  private def keyOf(pass: String): Key = Key(Keys.tasks("rebuild" :: task.names ::: List(pass)), Keys.join(aggregate))

  private def firstProgress: Option[PassProgress] = store.get(Set(first)).get(first).map(row => Records.pass.decode(row.text))

  private def put(pass: Key, version: Long, progress: PassProgress): Write = Write.change(pass, version, Records.pass.encode(progress))
}
