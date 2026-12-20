package crucible.runtime.internal

import crucible.runtime.{DeadLetter, Json}
import crucible.runtime.Store.{Key, Partition}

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

  final case class Letter(deadLetter: DeadLetter, job: Job)

  /**
    * The id of a dead letter, which tells the partition of its instance so that it is found at once, and the task that failed.
    */
  final case class LetterId(partition: Partition, task: Key, id: String)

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
  val letterId: Json[LetterId]     = Json.derived
  val position: Json[Long]         = Json.derived

  private val names: Json[List[String]] = Json.derived

  /**
    * The key with these names, as a JSON text, so that `a` and `b` aren't confused with `a,b`.
    */
  def key(first: String, others: String*): Key = Key(names.encode(first :: others.toList))

  // The stream of the events of an event-sourced instance, in its partition.
  val history: Key = key("history")
  // The stream of a directory.
  val ids: Key     = key("ids")
  // It is put with each entry of `ids`, so its version is their number, which a store doesn't give for a stream.
  val lastId: Key  = key("last-id")

  def instance(aggregate: String, id: String): Partition = Partition(s"aggregate/$aggregate", id)

  /**
    * The partition that lists the instances of an event-sourced `aggregate`.
    */
  def directory(aggregate: String): Partition = Partition("instances", key(aggregate))
}
