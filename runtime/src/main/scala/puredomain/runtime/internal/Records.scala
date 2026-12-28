package puredomain.runtime.internal

import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker

import puredomain.runtime.{DeadLetter, Json}
import puredomain.runtime.Store.Key

// The texts of the rows of a runtime. All are JSON except those of a `Content`.
private[puredomain] object Records {

  // The state of an instance or the value of a key of a view, with its `id`. A state that is only in a table of the
  // application has no rank.
  final case class Content(rank: Option[String], id: String, json: String) {
    def text: String = s"${rank.getOrElse("")} $id\n$json"
  }

  object Content {
    // None for a state that was never saved or that is deleted, whose text is empty.
    def in(text: String): Option[Content] = Option.when(text.nonEmpty) {
      val (space, line) = (text.indexOf(' '), text.indexOf('\n'))
      Content(Some(text.take(space)).filter(_.nonEmpty), text.slice(space + 1, line), text.drop(line + 1))
    }
  }

  // The outcome of a command that was sent with an id.
  final case class Receipt(command: String, context: String, rejection: Option[String], outcome: String)

  // `due` is in milliseconds. It is the time of the next attempt if the command failed.
  final case class Deadline(due: Long, command: String, context: String, isRetry: Boolean = false)

  // `time` is when the event was emitted or replayed, in milliseconds.
  final case class Job(id: String, time: Long, event: String, isReplay: Boolean = false)

  // How far a task is in its entries. `position` is the version that the head has if no entry comes after those that are
  // done. `failures` counts those of the next entry, or those of `onFailure` once a policy gave up on it. `deadlines` are
  // the commands that it has read and not sent yet.
  final case class Progress(
    position: Long = 0L,
    failures: Int = 0,
    deadlines: Vector[Deadline] = Vector.empty,
    giveUp: Option[GiveUp] = None
  )

  // How far a pass of a rebuild is. `last` is the last instance that it has folded, in the index.
  final case class PassProgress(last: Option[String], isOver: Boolean)

  // The task of a version of a view that started to read an aggregate at `time`.
  final case class Addition(task: List[String], time: Long)

  final case class GiveUp(attempts: Int, error: String)

  // `task` is the group of the task that failed, for the instance `id`.
  final case class Letter(deadLetter: DeadLetter, job: Job, task: String, id: String)

  // The events that one command emitted, or none where the instance was deleted. `time` is in milliseconds. `before` is
  // the saved state before them, for a view that is being filled.
  final case class Batch(time: Long, events: Vector[String], before: Option[Before] = None)

  final case class Before(rank: String, state: String)

  // The state after the entry at `position` of a history, or none where the instance was deleted.
  final case class Snapshot(position: Long, state: Option[String])

  val receipt: Json[Receipt]          = Json.derived
  val deadline: Json[Deadline]        = Json.derived
  // Its codec leaves out what is empty, such as `before` in a history.
  val batch: Json[Batch]              = new Json(JsonCodecMaker.make)
  val job: Json[Job]                  = Json.derived
  val progress: Json[Progress]        = Json.derived
  val letter: Json[Letter]            = Json.derived
  val pass: Json[PassProgress]        = Json.derived
  val snapshot: Json[Snapshot]        = Json.derived
  val additions: Json[List[Addition]] = Json.derived
}

// A row that a task has taken, with its version since then.
final private[puredomain] case class Claim(key: Key, version: Long, text: String)
