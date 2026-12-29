package app

import puredomain.*

object Fault extends Aggregate[String, Unit] {
  final case class State(results: List[Int]) {
    def add(result: Int): State = copy(results :+ result)
  }

  enum Event {
    case Divided(result: Int)
  }

  enum Command[+E, +A] {
    case Divide(by: Int) extends Command[Nothing, Int]
    case Average         extends Command[Nothing, Int]
    case First(by: Int)  extends Command[Nothing, Int]
    case Share           extends Command[Nothing, Int]
    case ShareLater      extends Command[Nothing, Unit]
  }

  def initial: State = State(Nil)

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Divide(by) => divide(by)
    case Command.Average    => state.results.sum / state.results.size
    case Command.First(by)  => if (state.results.isEmpty) divide(by) else throw new ExceptionInInitializerError("a bug")
    case Command.Share      => if (state.results.isEmpty) throw new ExceptionInInitializerError("a bug") else divide(state.results.size)
    case Command.ShareLater =>
      schedule(0.seconds)(Command.Share)
      schedule(0.seconds)(Command.Divide(4))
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
    case (id, Fault.Event.Divided(result)) => if (id.startsWith("bad")) throw new IllegalStateException("a bug") else update(id)(_ :+ result)
  }
}

object Solid extends View[String, List[Int]] {
  def initial = Nil

  val on = from(Fault) { case (id, Fault.Event.Divided(result)) => update(id)(_ :+ result) }
}

val Faulty = Model(Fault)(Fragile, Solid)
