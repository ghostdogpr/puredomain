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
    * The graph as a Mermaid state diagram. The label of a transition has its command, its conditions in brackets, and
    * its rejections after a cross. When a command has several transitions from a state, the one without conditions is
    * labelled `[otherwise]`. A transition that always rejects is a note on its state.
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
    * What one case declares: in the state `from`, `command` leads to one of the states in `to`, or is rejected with one
    * of `rejections`. `to` is empty if the case always rejects. `conditions` has the guards as they are written, and
    * what the patterns require of the fields, such as `track = 0` for `Playing(0)`.
    */
  final case class Transition(from: String, command: String, to: List[String], rejections: List[String], conditions: List[String])

  // The words that Mermaid doesn't accept as the id of a state, whatever their letter case, and the ids of its own
  // nodes.
  private val Keywords =
    List("accDescr", "accTitle", "class", "classDef", "click", "default", "href", "note", "scale", "state", "stateDiagram", "style") ++
      List("root", "root_start", "root_end")

  // Whether Mermaid accepts the name as an id. After a line that ends with `direction`, it also misreads a name that
  // starts with a direction, such as the LR of `LRU`.
  private def isPlain(name: String): Boolean =
    name.matches("[a-zA-Z][a-zA-Z0-9_]*") && !name.matches("(?i)(tb|bt|rl|lr).*") && !Keywords.exists(_.equalsIgnoreCase(name))

  // Escapes the characters that end a label, start a comment, or are read as Markdown or a formula. It also escapes the
  // space after `direction`, since Mermaid reads `direction LR` as a setting of the diagram.
  private def escape(label: String): String =
    label
      .flatMap {
        case c @ ('#' | ';' | ':' | '%' | '<' | '>' | '"' | '{' | '}' | '_' | '*' | '`' | '@' | '$' | '~' | '\\') => s"#${c.toInt};"
        case c                                                                                                    => c.toString
      }
      // As in `Set[Int](1)`, which looks like a Markdown link.
      .replace("](", "#93;(")
      .replaceAll("(?i)(direction)\\s+", "$1#32;")
}
