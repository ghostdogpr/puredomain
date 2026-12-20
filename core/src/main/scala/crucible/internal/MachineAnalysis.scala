package crucible.internal

import crucible.Graph

// Computes the graph of a state machine and its problems from the names that its cases use, without macros. `P` is the
// position of a case in the user's code.
final private[crucible] case class MachineAnalysis[P](states: List[String], initial: String, cases: List[MachineAnalysis.Outer[P]]) {
  import MachineAnalysis.*

  // A state that no case names is final, even if a wildcard matches it.
  private def from(o: Outer[P]): List[String] =
    states.filter(s => o.pattern.names.contains(s) || (o.pattern.covers.contains(s) && cases.exists(_.pattern.names.contains(s))))

  // For each outer case, the transitions of each of its commands, or why the command never applies. A case without a
  // guard that matches every value of a command hides it from the later ones.
  private val (_, results) = cases.foldLeft((Map.empty[Pair, P], List.empty[(P, List[Either[Problem[P], List[Graph.Transition]]])])) {
    case ((winners, results), o) =>
      val (decided, result) = o.commands.foldLeft((winners, List.empty[Either[Problem[P], List[Graph.Transition]]])) {
        case ((decided, result), in) =>
          val pairs          = from(o).flatMap(s => in.pattern.names.map(Pair(s, _)))
          val (hidden, live) = pairs.partitionMap(p => decided.get(p).map(Hidden(p, _)).toLeft(p))
          val accepted       = if (in.guard.isEmpty) live.filter(p => in.pattern.covers.contains(p.command)) else Nil
          val transitions    = live.map { p =>
            val conditions = o.pattern.restriction(p.state).toList ++ o.guard ++ in.pattern.restriction(p.command) ++ in.guard
            Graph.Transition(p.state, p.command, in.targets.map(_.getOrElse(p.state)).distinct, in.rejections, conditions)
          }
          (decided ++ accepted.map(_ -> in.at), result :+ Either.cond(live.nonEmpty, transitions, Problem(in.at, hidden)))
      }
      (if (o.guard.isEmpty) winners ++ decided.filter((p, _) => o.pattern.covers.contains(p.state)) else winners, results :+ (o.at -> result))
  }

  val graph: Graph = Graph(initial, states, results.flatMap(_._2).flatMap(_.getOrElse(Nil)))

  val problems: List[Problem[P]] = {
    val (dead, applying) = results.map((at, result) => (at, result.flatMap(_.left.toOption), result.exists(_.isRight))).partition(!_._3)
    dead.map((at, ps, _) => Problem(at, ps.flatMap(_.hidden))) ++ applying.flatMap(_._2)
  }

  def graphProblems: List[(state: String, message: String)] = {
    val next      = graph.transitions.groupMapReduce(_.from)(_.to.toSet)(_ ++ _)
    val reachable = fixpoint(Set(initial))(seen => seen ++ seen.flatMap(next.getOrElse(_, Set.empty)))
    val finishing = fixpoint(graph.finalStates.toSet)(done => done ++ graph.transitions.filter(_.to.exists(done)).map(_.from))
    states.flatMap { state =>
      if (!reachable(state)) List((state, s"$state can't be reached from the initial state."))
      else if (!finishing(state)) List((state, s"$state never finishes: no final state, one that accepts no command, can be reached from it."))
      else Nil
    }
  }
}

private[crucible] object MachineAnalysis {

  // The names of the cases that a pattern can match, and in `covers` those of which it matches every value.
  final case class Matched(named: List[(name: String, pattern: String)], covers: List[String]) {
    def names: List[String] = named.map(_.name).distinct

    def restriction(name: String): Option[String] =
      Option.when(!covers.contains(name))(named.filter(_.name == name).map(_.pattern).distinct.mkString(" | "))
  }

  final case class Outer[P](at: P, pattern: Matched, guard: Option[String], commands: List[Inner[P]])

  // A target that is None is the state that the case is in.
  final case class Inner[P](at: P, pattern: Matched, guard: Option[String], targets: List[Option[String]], rejections: List[String])

  final case class Pair(state: String, command: String)

  final case class Hidden[P](pair: Pair, by: P)

  // `hidden` has the earlier cases that handle the same commands. It is empty if the case only matches final states.
  final case class Problem[P](at: P, hidden: List[Hidden[P]]) {
    def message(where: P => String): String =
      if (hidden.isEmpty) "This case never applies: it only matches states that no case names, which are final."
      else {
        // Cases on one line share a place, so they are named together.
        val handled = inOrder(hidden.map(h => where(h.by) -> h.pair)).map { (place, pairs) =>
          val commands = inOrder(pairs.map(_.command).distinct.map(c => pairs.collect { case Pair(s, `c`) => s }.distinct -> c))
          val verb     = if (pairs.map(_.command).distinct.size == 1) "is" else "are"
          s"${and(commands.map((states, cs) => s"${and(cs)} in ${and(states)}"))} $verb already handled at $place"
        }
        s"This case never applies: ${handled.mkString("; ")}."
      }
  }

  private def fixpoint(start: Set[String])(grow: Set[String] => Set[String]): Set[String] = {
    val next = grow(start)
    if (next == start) start else fixpoint(next)(grow)
  }

  private def inOrder[K, V](pairs: List[(K, V)]): List[(K, List[V])] =
    pairs.map(_._1).distinct.map(k => k -> pairs.collect { case (key, v) if key == k => v })

  private def and(names: List[String]): String = names.reverse match {
    case last :: (rest @ (_ :: _)) => s"${rest.reverse.mkString(", ")} and $last"
    case _                         => names.mkString
  }
}
