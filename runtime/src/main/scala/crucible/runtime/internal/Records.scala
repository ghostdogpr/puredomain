package crucible.runtime.internal

import crucible.runtime.{DeadLetter, Json}

/**
  * What the runtime keeps besides the values of a model, which are in it as JSON texts.
  */
private[runtime] object Records {

  /**
    * The outcome of a command that was sent with an id.
    */
  final case class Receipt(command: String, context: String, rejection: Option[String], outcome: String)

  final case class Deadline(command: String, context: String)

  /**
    * The events of one command for a view, with the version of their instance after it.
    */
  final case class Emission(version: Long, events: Vector[String])

  final case class Job(id: String, failures: Int, event: String)

  final case class Letter(shown: DeadLetter, job: Job)

  val receipt: Json[Receipt]        = Json.derived
  val deadline: Json[Deadline]      = Json.derived
  val emission: Json[Emission]      = Json.derived
  val job: Json[Job]                = Json.derived
  val letters: Json[Vector[Letter]] = Json.derived
  val version: Json[Long]           = Json.derived
}
