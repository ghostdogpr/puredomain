package puredomain

import scala.language.experimental.safe

/**
  * The states and the transitions of a state machine, read from its code, as in `Delivery.machine.graph`.
  */
final case class Graph(initial: String, states: List[String], transitions: List[Graph.Transition]) {

  /**
    * The states that no transition leaves.
    */
  def finalStates: List[String] = states.filterNot(s => transitions.exists(_.from == s))

  /**
    * Renders state changes as a Mermaid diagram. Labels show commands and conditions. States with no outgoing
    * moves appear in green.
    */
  def mermaid: String = {
    def label(t: Graph.Transition)                  = {
      val alternatives = transitions.count(o => o.from == t.from && o.command == t.command)
      val conditions   = if (t.conditions.isEmpty && alternatives > 1) List("otherwise") else t.conditions
      Graph.escape(t.command + (if (conditions.isEmpty) "" else conditions.mkString(" [", ", ", "]")))
    }
    val ids                                         = states.zip(Graph.ids(states)).toMap
    def id(state: String)                           = ids.getOrElse(state, state)
    def members(states: List[String], kind: String) = Option.when(states.nonEmpty)(s"  class ${states.map(id).mkString(", ")} $kind")
    val moves                                       = transitions.flatMap(t => t.to.filter(_ != t.from).map(t -> _))
    val ends                                        = states.diff(moves.map(_._1.from))
    val lines                                       = List("stateDiagram-v2", "  direction LR") ++
      states.filterNot(Graph.isPlain).map(state => s"""  state "${Graph.escape(state)}" as ${id(state)}""") ++
      List(s"  [*] --> ${id(initial)}") ++
      moves.map((t, to) => s"  ${id(t.from)} --> ${id(to)} : ${label(t)}") ++
      ends.map(state => s"  ${id(state)} --> [*]") ++
      List(Graph.style("active", "#cfe2f7", "#4a7fb5"), Graph.style("final", "#bfe3b4", "#4a8b35")) ++
      members(states.diff(ends), "active") ++
      members(ends, "final")
    lines.mkString("\n")
  }
}

object Graph {

  /**
    * A case for `command` in state `from`. An empty `to` means the case always rejects. `conditions` includes guards
    * and pattern constraints such as `track = 0` for `Playing(0)`.
    */
  final case class Transition(from: String, command: String, to: List[String], conditions: List[String])

  private[puredomain] def style(kind: String, fill: String, stroke: String): String =
    s"  classDef $kind fill:$fill,stroke:$stroke,color:#1d1a16"

  private[puredomain] def ids(names: List[String]): List[String] =
    names.zipWithIndex.map { (name, index) =>
      def unusedId(id: String): String = if (names.contains(id)) unusedId(id + "_") else id
      if (isPlain(name) && names.indexOf(name) == index) name else unusedId(s"s$index")
    }

  private val Keywords =
    List("accDescr", "accTitle", "class", "classDef", "click", "default", "href", "note", "scale", "state", "stateDiagram", "style") ++
      List("root", "root_start", "root_end")

  // Avoid reserved words and direction prefixes. Mermaid can read the LR in LRU as a layout instruction.
  private def isPlain(name: String): Boolean =
    name.matches("[A-Z][a-zA-Z0-9_]*") && !name.matches("(?i)(tb|td|bt|rl|lr).*") && !Keywords.exists(_.equalsIgnoreCase(name))

  // Mermaid can interpret label text as Markdown, a formula or a directive such as `direction LR`.
  private[puredomain] def escape(label: String): String =
    label
      .flatMap {
        case c @ ('#' | ';' | ':' | '%' | '<' | '>' | '"' | '{' | '}' | '_' | '*' | '`' | '@' | '$' | '~' | '\\') => s"#${c.toInt};"
        case c                                                                                                    => c.toString
      }
      // As in `Set[Int](1)`, which looks like a Markdown link.
      .replace("](", "#93;(")
      .replaceAll("(?i)(direction)\\s+", "$1#32;")
}
