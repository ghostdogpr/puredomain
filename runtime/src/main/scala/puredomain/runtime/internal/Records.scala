package puredomain.runtime.internal

import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker

import puredomain.runtime.{DeadLetter, Json}
import puredomain.runtime.Store.{Change, Key, Wake}

// What the runtime stores besides the values of a model. These values are in the records as JSON texts.
private[runtime] object Records {

  // The outcome of a command that was sent with an id.
  final case class Receipt(command: String, context: String, rejection: Option[String], outcome: String)

  // `due` is in milliseconds. It is the time of the next attempt if the command failed.
  final case class Deadline(due: Long, command: String, context: String, isRetry: Boolean = false)

  // `time` is when the event was emitted or replayed, in milliseconds.
  final case class Job(id: String, time: Long, event: String)

  // How far a task is in its stream. `failures` counts those of the entry after `position`, or those of `onFailure`
  // once a policy gave up on it. `deadlines` are the commands that it has read and not sent yet.
  final case class Progress(position: Long, failures: Int = 0, deadlines: Vector[Deadline] = Vector.empty, giveUp: Option[GiveUp] = None)

  // How far a pass of a rebuild is. `last` is the rank of the last instance that it has folded.
  final case class PassProgress(last: Option[String], isOver: Boolean)

  // The task of a version of a view that started to read an aggregate at `time`, and the name of its streams.
  final case class Addition(task: String, streams: String, time: Long) {
    def delivery(id: String, entries: Vector[String]): Map[Key, Change] =
      Map(Key(task, id) -> Change(wake = Some(Wake.Start)), Key(streams, id) -> Change(append = entries))
  }

  final case class GiveUp(attempts: Int, error: String)

  // `task` is the key of the task that failed.
  final case class Letter(deadLetter: DeadLetter, job: Job, task: Key)

  // The events that one command emitted, or none where the instance was deleted. `time` is in milliseconds. `before` is
  // the saved state before them, for a view that is being filled.
  final case class Batch(time: Long, events: Vector[String], before: Option[String] = None)

  // The state after the entry at `position` of a history, or none where the instance was deleted.
  final case class Snapshot(position: Long, state: Option[String])

  val receipt: Json[Receipt]   = Json.derived
  val deadline: Json[Deadline] = Json.derived
  // Its codec leaves out what is empty, such as `before` in a history.
  val batch: Json[Batch]       = new Json(JsonCodecMaker.make)
  val job: Json[Job]           = Json.derived
  val progress: Json[Progress] = Json.derived
  val letter: Json[Letter]     = Json.derived
  val pass: Json[PassProgress] = Json.derived
  val snapshot: Json[Snapshot] = Json.derived

  val additions: Json[List[Addition]] = Json.derived

  private val names: Json[List[String]] = Json.derived

  // Joined as a JSON array, so that the names `a` and `b` can't be confused with the name `a,b`.
  def name(first: String, others: String*): String = names.encode(first :: others.toList)

  // The names of the receipts of the commands that a policy sends for `job`, and of those that the application sends to
  // the instance `id`.
  def receiptsOf(job: Job): String                      = name("receipt", job.id)
  def receiptsOf(aggregate: String, id: String): String = name("receipt", aggregate, id)

  def states(aggregate: String): String = name("latest state", aggregate)

  def values(view: String): String = name("view", view)

  def history(aggregate: String): String = name("history", aggregate)

  def snapshots(aggregate: String): String = name("snapshot", aggregate)

  def additionsOf(aggregate: String): Key = Key(name("additions"), name(aggregate))
}
