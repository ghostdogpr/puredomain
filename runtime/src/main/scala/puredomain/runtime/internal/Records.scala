package puredomain.runtime.internal

import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker

import puredomain.runtime.{DeadLetter, Json}
import puredomain.runtime.Store.Key

private[puredomain] object Records {

  // Only states found exclusively in application tables lack a rank.
  final case class Content(rank: Option[String], id: String, json: String) {
    def text: String = s"${rank.getOrElse("")} $id\n$json"
  }

  object Content {
    // An empty row represents an absent or deleted state.
    def in(text: String): Option[Content] = Option.when(text.nonEmpty) {
      val (space, line) = (text.indexOf(' '), text.indexOf('\n'))
      Content(Some(text.take(space)).filter(_.nonEmpty), text.slice(space + 1, line), text.drop(line + 1))
    }
  }

  final case class Receipt(command: String, context: String, rejection: Option[String], outcome: String)

  // `due` is in milliseconds. It is the time of the next attempt if the command failed.
  final case class Deadline(due: Long, command: String, context: String, isRetry: Boolean = false)

  // `time` is when the event was emitted or replayed, in milliseconds.
  final case class Job(id: String, time: Long, event: String, isReplay: Boolean = false)

  // `position` tracks the head version through the last completed delivery. After give-up, `failures` counts attempts
  // of `onFailure`.
  final case class Progress(
    position: Long = 0L,
    failures: Int = 0,
    deadlines: Vector[Deadline] = Vector.empty,
    giveUp: Option[GiveUp] = None
  )

  final case class PassProgress(last: Option[String], isOver: Boolean)

  // The task of a version of a view that started to read an aggregate at `time`.
  final case class Addition(task: List[String], time: Long)

  final case class GiveUp(attempts: Int, error: String)

  final case class Letter(deadLetter: DeadLetter, job: Job, task: String, id: String)

  // A rebuild uses `before` to initialize the view before folding these events. An empty history batch marks
  // deletion.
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

final private[puredomain] case class Claim(key: Key, version: Long, text: String)
