package crucible

import scala.language.experimental.safe

/**
  * The shape of a state machine, read from its declaration: its states, the initial one, and its transitions. A state
  * that no transition leaves is final. A state machine's graph is `machine.graph`, and its diagram is the state
  * machine's `mermaid`, as in `Delivery.mermaid`.
  */
final case class Graph(initial: String, states: List[String], transitions: List[Graph.Transition]) {

  /**
    * The states that no transition leaves.
    */
  def finalStates: List[String] = states.filterNot(s => transitions.exists(_.from == s))

  /**
    * The states that can't be reached from the initial state, and those from which no final state can be reached. A
    * state machine with such a problem doesn't compile.
    */
  def problems: List[Graph.Problem] = {
    val next      = transitions.groupMapReduce(_.from)(_.to.toSet)(_ ++ _)
    val reachable = Graph.fixpoint(Set(initial))(seen => seen ++ seen.flatMap(next.getOrElse(_, Set.empty)))
    val finishing = Graph.fixpoint(finalStates.toSet)(done => done ++ transitions.filter(_.to.exists(done)).map(_.from))
    states.flatMap { state =>
      if (!reachable(state)) List(Graph.Problem.Unreachable(state))
      else if (!finishing(state)) List(Graph.Problem.NeverFinishes(state))
      else Nil
    }
  }

  /**
    * The state machine as a Mermaid state diagram. Each transition is labelled with its command, its conditions in
    * brackets, and its rejections after a cross. When a command has several transitions from a state, the one without
    * conditions is labelled `[otherwise]`. A transition that only rejects is a note on its state. A state whose name
    * Mermaid can't take as an id, such as one with a space, is declared with another id.
    */
  def mermaid: String = {
    def label(t: Graph.Transition) = {
      val alternatives = transitions.count(o => o.from == t.from && o.command == t.command)
      val conditions   = if (t.conditions.isEmpty && alternatives > 1) List("otherwise") else t.conditions
      val when         = if (conditions.isEmpty) "" else conditions.mkString(" [", ", ", "]")
      Graph.escape(t.command + when + (if (t.rejections.isEmpty) "" else t.rejections.mkString(" / ✗ ", ", ", "")))
    }
    val ids                        = states.foldLeft(Map.empty[String, String]) { (ids, state) =>
      def unusedId(id: String): String = if (states.contains(id) || ids.values.exists(_ == id)) unusedId(id + "_") else id
      ids.updated(state, if (Graph.isPlain(state)) state else unusedId(s"s${ids.size}"))
    }
    def id(state: String)          = ids.getOrElse(state, state)
    val lines                      = List("stateDiagram-v2", "  direction LR") ++
      states.filterNot(Graph.isPlain).map(state => s"""  state "${Graph.escape(state)}" as ${id(state)}""") ++
      List(s"  [*] --> ${id(initial)}") ++
      transitions.flatMap(t => t.to.map(to => s"  ${id(t.from)} --> ${id(to)} : ${label(t)}")) ++
      transitions.filter(_.to.isEmpty).map(t => s"  note right of ${id(t.from)} : ${label(t)}") ++
      finalStates.map(state => s"  ${id(state)} --> [*]")
    lines.mkString("\n")
  }
}

object Graph {

  /**
    * The transitions that one case declares. In the state `from`, `command` goes to one of the states `to` or is
    * rejected with one of `rejections`. `conditions` say when the case applies, as written: the patterns that match only
    * some values, such as `Playing(0)`, and the guards. A transition with an empty `to` only rejects.
    */
  final case class Transition(from: String, command: String, to: List[String], rejections: List[String], conditions: List[String])

  /**
    * A problem of a graph's shape, at one of its states.
    */
  enum Problem {
    case Unreachable(state: String)
    case NeverFinishes(state: String)

    def state: String

    def message: String = this match {
      case Unreachable(state)   => s"$state can't be reached from the initial state."
      case NeverFinishes(state) => s"$state never finishes: no final state, one that accepts no command, can be reached from it."
    }
  }

  // Mermaid takes a name of ASCII letters, digits and underscores, not starting with a digit, as an id.
  private def isPlain(name: String): Boolean = {
    def letter(c: Char) = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'
    name.headOption.exists(letter) && name.forall(c => letter(c) || (c >= '0' && c <= '9'))
  }

  // These characters would end a Mermaid label or start a comment, so they become entity codes.
  private def escape(label: String): String =
    label.flatMap {
      case c @ ('#' | ';' | ':' | '%' | '<' | '>' | '"' | '{' | '}') => s"#${c.toInt};"
      case c                                                         => c.toString
    }

  private def fixpoint(start: Set[String])(grow: Set[String] -> Set[String]): Set[String] = {
    val next = grow(start)
    if (next == start) start else fixpoint(next)(grow)
  }
}
