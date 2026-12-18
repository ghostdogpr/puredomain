package fixtures

import crucible.*

/**
  * A job whose states are a sealed trait that groups some of them. A paused job goes back to the queue if it hasn't made
  * progress yet, and pausing a job that doesn't run leaves it as it is.
  */
object Job extends StateMachine[String, Unit] {
  sealed trait State

  object State {
    sealed trait Active                  extends State
    case object Queued                   extends Active
    final case class Running(done: Int)  extends Active
    final case class Paused(done: Int)   extends State
    case object Finished                 extends State
    final case class Failed(why: String) extends State
    case object Cancelled                extends State
  }

  enum Command {
    case Start
    case Advance(by: Int)
    case Pause
    case Resume
    case Fail(why: String)
    case Cancel
  }

  import Command.*
  import State.*

  val machine = states(Queued) {
    case Queued             => { case Start => Running(0) }
    case Running(0)         => { case Pause => Queued }
    case Running(done)      => {
      case Advance(by) => if (done + by >= 100) Finished else Running(done + by)
      case Pause       => Paused(done)
    }
    case Paused(done)       => { case Resume => Running(done) }
    case Queued | Paused(_) => { case Pause => state }
    case _: Active          => { case Fail(why) => Failed(why) }
    case _                  => { case Cancel => Cancelled }
  }
}

val Jobs = Model[Unit](Job)
