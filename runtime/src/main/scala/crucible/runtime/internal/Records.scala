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
    * The id of a dead letter, which tells the partition of its instance so that it is found at once.
    */
  final case class LetterId(partition: Partition, id: String)

  val receipt: Json[Receipt]        = Json.derived
  val deadline: Json[Deadline]      = Json.derived
  // The events of one command, for a view.
  val events: Json[Vector[String]]  = Json.derived
  val job: Json[Job]                = Json.derived
  val progress: Json[Progress]      = Json.derived
  val letters: Json[Vector[Letter]] = Json.derived
  val letterId: Json[LetterId]      = Json.derived
  val partition: Json[Partition]    = Json.derived
  val policy: Json[String]          = Json.derived
  val position: Json[Long]          = Json.derived

  private val names: Json[List[String]] = Json.derived

  /**
    * The key with these names, as a JSON text, so that `a` and `b` aren't confused with `a,b`.
    */
  def key(first: String, others: String*): Key = Key(names.encode(first :: others.toList))
}
