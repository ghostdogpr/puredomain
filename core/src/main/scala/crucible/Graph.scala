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

  // The words that Mermaid reads as its own where a state's id goes, in any case, and the ids that it gives to its own nodes.
  private val Keywords =
    List("accDescr", "accTitle", "class", "classDef", "click", "default", "href", "note", "scale", "state", "stateDiagram", "style") ++
      List("root", "root_start", "root_end")

  // Mermaid takes such a name as an id, unless it is one of its own words. It also reads the LR of `LRU`, or another direction, with
  // a line before it that ends with `direction`.
  private def isPlain(name: String): Boolean =
    name.matches("[a-zA-Z][a-zA-Z0-9_]*") && !name.matches("(?i)(tb|bt|rl|lr).*") && !Keywords.exists(_.equalsIgnoreCase(name))

  // These characters would end a Mermaid label, start a comment or be read as Markdown or a formula, so they become entity codes, and
  // so does the space after `direction`, since Mermaid reads a `direction LR` as nothing else.
  private def escape(label: String): String =
    label
      .flatMap {
        case c @ ('#' | ';' | ':' | '%' | '<' | '>' | '"' | '{' | '}' | '_' | '*' | '`' | '@' | '$' | '~' | '\\') => s"#${c.toInt};"
        case c                                                                                                    => c.toString
      }
      // As in `Set[Int](1)`, which has the form of a link.
      .replace("](", "#93;(")
      .replaceAll("(?i)(direction)\\s+", "$1#32;")
}
