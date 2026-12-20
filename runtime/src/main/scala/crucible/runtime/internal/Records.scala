package crucible.runtime.internal

import crucible.runtime.{DeadLetter, Json}
import crucible.runtime.Store.Key

/**
  * What the runtime keeps besides the values of a model, which are in it as JSON texts.
  */
private[runtime] object Records {

  /**
    * The outcome of a command that was sent with an id.
    */
  final case class Receipt(command: String, context: String, rejection: Option[String], outcome: String)

  /**
    * A command to send at the time `due`, in milliseconds.
    */
  final case class Deadline(due: Long, command: String, context: String)

  final case class Job(id: String, event: String)

  /**
    * How far a task is in its stream, whose entries it has completed up to `position`. `failures` counts those of the next entry,
    * and `deadlines` are the commands that it has read and not sent yet.
    */
  final case class Progress(position: Long, failures: Int, deadlines: Vector[Deadline])

  /**
    * A dead letter, with its job and the key of the task that failed to do it.
    */
  final case class Letter(deadLetter: DeadLetter, job: Job, task: Key)

  /**
    * The events that one command emitted at the time `time`, in milliseconds.
    */
  final case class Batch(time: Long, events: Vector[String])

  val receipt: Json[Receipt]       = Json.derived
  val deadline: Json[Deadline]     = Json.derived
  val batch: Json[Batch]           = Json.derived
  val job: Json[Job]               = Json.derived
  val progress: Json[Progress]     = Json.derived
  // None once it was removed.
  val letter: Json[Option[Letter]] = Json.derived
  val position: Json[Long]         = Json.derived

  private val names: Json[List[String]] = Json.derived

  /**
    * These names as one JSON text, so that `a` and `b` aren't confused with `a,b`.
    */
  def name(first: String, others: String*): String = names.encode(first :: others.toList)

  /**
    * The name of the streams of the events of `aggregate`, if it is event-sourced.
    */
  def history(aggregate: String): String = name("history", aggregate)

  /**
    * The stream of the ids of the instances of an event-sourced `aggregate`.
    */
  def directory(aggregate: String): Key = Key(Instances, name(aggregate))

  val Instances: String = name("instances")
}
