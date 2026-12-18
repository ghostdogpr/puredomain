package crucible.internal

import crucible.Graph

/**
  * Computes the final states, the graph and the cases that never apply of a state machine, from a description of its
  * cases that uses only names: the states and commands each case matches, its guard and its targets. MachineReader
  * builds this description from the user's code; `P` is the position of a case in that code, used in error messages.
  */
final private[crucible] case class MachineAnalysis[P](name: String, states: List[String], initial: String, cases: List[MachineAnalysis.Outer[P]]) {
  import MachineAnalysis.*

  /**
    * A state that no case names is final; a wildcard does not make it accept commands.
    */
  val finalStates: List[String] = states.filterNot(s => cases.exists(_.pattern.names.contains(s)))

  private def from(o: Outer[P]): List[String] =
    states.filter(s => o.pattern.names.contains(s) || (o.pattern.covers.contains(s) && !finalStates.contains(s)))

  // A command goes to the first case that accepts it. A case with no guard that covers the command hides it from the
  // later cases.
  private val uses: List[(Outer[P], List[Use[P]])] =
    cases
      .foldLeft((Map.empty[Pair, P], List.empty[(Outer[P], List[Use[P]])])) {
        case ((winners, used), o) =>
          val (decided, us) = o.commands.foldLeft((winners, List.empty[Use[P]])) {
            case ((decided, us), in) =>
              val pairs          = for {
                s <- from(o)
                c <- in.pattern.names
              } yield Pair(s, c)
              val (hidden, live) = pairs.partitionMap(p => decided.get(p).map(Hidden(p, _)).toLeft(p))
              val accepted       = if (in.guard.isEmpty) live.filter(p => in.pattern.covers.contains(p.command)) else Nil
              (decided ++ accepted.map(_ -> in.at), us :+ Use(in, live, hidden))
          }
          (if (o.guard.isEmpty) winners ++ decided.filter((p, _) => o.pattern.covers.contains(p.state)) else winners, used :+ (o -> us))
      }
      ._2

  val graph: Graph = Graph(
    name,
    initial,
    states,
    uses.flatMap { (o, us) =>
      us.flatMap { u =>
        u.live.map { p =>
          val conditions = o.pattern.restriction(p.state).toList ++ o.guard ++ u.inner.pattern.restriction(p.command) ++ u.inner.guard
          val targets    = if (u.inner.stays) (u.inner.targets :+ p.state).distinct else u.inner.targets
          Graph.Transition(p.state, p.command, targets, u.inner.rejections, conditions)
        }
      }
    }
  )

  val problems: List[Problem[P]] = {
    val (dead, applying) = uses.partition((_, us) => us.forall(_.live.isEmpty))
    val applied          = applying.flatMap(_._2)
    dead.map((o, us) => Problem(o.at, us.flatMap(_.hidden))) ++
      inOrder(applied.map(u => u.inner -> u)).collect {
        case (in, each) if each.forall(_.live.isEmpty) => Problem(in.at, each.flatMap(_.hidden))
      }
  }
}

private[crucible] object MachineAnalysis {

  /**
    * Describes what a pattern matches, by name. The analysis uses it to tell whether a case always applies to a state
    * or command, or only to some of its values.
    */
  final case class Matched(names: List[String], covers: List[String], restricted: List[(name: String, pattern: String)]) {

    def restriction(name: String): Option[String] =
      restricted.filter(_.name == name).map(_.pattern).distinct match {
        case Nil   => None
        case texts => Some(texts.mkString(" | "))
      }
  }

  final case class Outer[P](at: P, pattern: Matched, guard: Option[String], commands: List[Inner[P]])

  // Several outer cases can share one inner case through a val, so `at` identifies it.
  final case class Inner[P](
    at: P,
    pattern: Matched,
    guard: Option[String],
    targets: List[String],
    stays: Boolean,
    rejections: List[String]
  )

  final case class Pair(state: String, command: String)

  final case class Hidden[P](pair: Pair, by: P)

  /**
    * A case that never applies, with the earlier cases that already handle each of its states and commands. A case that
    * hides nothing never applies because it only matches final states.
    */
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

  private def inOrder[K, V](pairs: List[(K, V)]): List[(K, List[V])] =
    pairs.map(_._1).distinct.map(k => k -> pairs.collect { case (key, v) if key == k => v })

  private def and(names: List[String]): String = names.reverse match {
    case last :: (rest @ (_ :: _)) => s"${rest.reverse.mkString(", ")} and $last"
    case _                         => names.mkString
  }

  final private case class Use[P](inner: Inner[P], live: List[Pair], hidden: List[Hidden[P]])
}
