package app

import crucible.*

/**
  * An aggregate with bugs: it divides by what it is given, and one of its views fails on the events of "bad" and of
  * "broken", with an error that isn't an exception for the second one.
  */
object Fault extends Aggregate[String, Unit] {
  final case class State(results: List[Int]) {
    def add(result: Int): State = copy(results :+ result)
  }

  enum Event {
    case Divided(result: Int)
  }

  enum Command[+E, +A] {
    case Divide(by: Int) extends Command[Nothing, Int]
    // It fails when there is no result, and changes nothing.
    case Average         extends Command[Nothing, Int]
    // It fails when there is a result already.
    case First(by: Int)  extends Command[Nothing, Int]
  }

  def initial: State = State(Nil)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Divide(by) => divide(by)
    case Command.Average    => state.results.sum / state.results.size
    case Command.First(by)  => if (state.results.isEmpty) divide(by) else throw new ExceptionInInitializerError("a bug")
  }

  private def divide(by: Int): Decide[Nothing, Int] = {
    val result = 100 / by
    update(_.add(result))
    emit(Event.Divided(result))
    result
  }
}

object Fragile extends View[String, List[Int]] {
  def initial = Nil

  val on = from(Fault) {
    case ("broken", _)                     => throw new ExceptionInInitializerError("an object that can't be initialized")
    case (id, Fault.Event.Divided(result)) => if (id.startsWith("bad")) throw new IllegalStateException("a bug") else at(id)(_ :+ result)
  }
}

object Solid extends View[String, List[Int]] {
  def initial = Nil

  val on = from(Fault) { case (id, Fault.Event.Divided(result)) => at(id)(_ :+ result) }
}

val Faulty = Model[Unit](Fault)(Fragile, Solid)
