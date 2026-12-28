package puredomain

import scala.annotation.publicInBinary
import scala.language.experimental.safe

import puredomain.internal.{Handler, Macros}

/**
  * A domain. It lists its aggregates and transactions, then its views and policies if it has any:
  * {{{
  * val Shop = Model(Inventory, Order, Delivery)(Sales, Billing)
  * }}}
  * A runtime only reaches what its model lists.
  */
final class Model[G <: Handler, W <: Subscriber] private (
  private[puredomain] val handlers: List[Handler],
  private[puredomain] val subscribers: List[W]
) extends caps.Pure {

  /**
    * The aggregates of this model.
    */
  val aggregates: List[Decider] = handlers.collect { case aggregate: Decider => aggregate }

  private[puredomain] def transactions: List[Transaction[?]] = handlers.collect { case transaction: Transaction[?] => transaction }

  private[puredomain] def policies: List[Policy[?]] = subscribers.collect { case policy: Policy[?] => policy }

  // Here and below, Singleton keeps the union of the types of the objects, which the compiler would otherwise widen.

  /**
    * Adds views and policies to this model.
    */
  def apply[V <: Subscriber & Singleton](subscribers: V*): Model[G, W | V] =
    new Model(handlers, Model.distinctMembers(this.subscribers ++ subscribers))

  /**
    * The model as a Mermaid flowchart. Its arrows go from an aggregate to the views and the policies that receive its
    * events, and from a policy or a transaction to what its header names.
    */
  def mermaid: String = {
    val parts                                       = Model.distinctMembers(aggregates ++ transactions ++ subscribers ++ policies.flatMap(_.header) ++ transactions.flatMap(_.header))
    def nameOf(part: AnyRef): String                = Model.nameOf(part.getClass)
    val ids                                         = parts.zip(Graph.ids(parts.map(nameOf)))
    def isLinked(from: AnyRef, to: AnyRef): Boolean = (from, to) match {
      case (aggregate: Decider, subscriber: Subscriber) => subscriber.on.all.exists(_.aggregate eq aggregate)
      case (policy: Policy[?], _)                       => policy.header.exists(_ eq to)
      case (transaction: Transaction[?], _)             => transaction.header.exists(_ eq to)
      case _                                            => false
    }
    def node(part: AnyRef, id: String): String      = {
      val (kind, open, close) = part match {
        case _: Decider        => ("aggregate", "[", "]")
        case _: Transaction[?] => ("transaction", "[[", "]]")
        case _: Policy[?]      => ("policy", "{{", "}}")
        case _: Capability[?]  => ("capability", "([", "])")
        case _                 => ("view", "[", "]")
      }
      s"""  $id$open"${Graph.escape(nameOf(part))}<br><small>$kind</small>"$close:::$kind"""
    }
    val arrows                                      = for {
      (from, fromId) <- ids
      (to, toId)     <- ids
      if isLinked(from, to)
    } yield s"  $fromId --> $toId"
    // Only added when it is used, so that the diagram of any other model stays the same.
    val styles                                      = parts.collectFirst { case _: Transaction[?] => Model.TransactionStyle }.toList ++ Model.Styles
    (List("flowchart LR") ++ ids.map(node(_, _)) ++ arrows ++ styles).mkString("\n")
  }
}

object Model {

  /**
    * A model with these aggregates and transactions.
    */
  def apply[G <: Handler & Singleton](handlers: G*): Model[G, Nothing] = new Model(distinctMembers(handlers.toList), Nil)

  // By reference, since an object may override equals.
  private[puredomain] def distinctMembers[M <: AnyRef](members: List[M]): List[M] =
    members.foldLeft(List.empty[M])((kept, member) => if (kept.exists(_ eq member)) kept else kept :+ member)

  // Safe mode doesn't allow NameTransformer.
  private val Symbols = List("tilde" -> "~", "eq" -> "=", "less" -> "<", "greater" -> ">", "bang" -> "!", "hash" -> "#", "percent" -> "%") ++
    List("up" -> "^", "amp" -> "&", "bar" -> "|", "times" -> "*", "div" -> "/", "plus" -> "+", "colon" -> ":") ++
    List("qmark" -> "?", "at" -> "@", "bslash" -> "\\")
  private val Code    = raw"\$$u([0-9A-F]{4})".r

  // A class that is declared in a method has a number after its name. Symbols are only decoded in the simple name,
  // since the `$bar` of a path can also start the name of a nested `barter`.
  private[puredomain] def nameOf(part: Class[?]): String = {
    val simple  = part.getSimpleName
    val decoded = Symbols.foldLeft(simple) { case (name, (code, symbol)) => name.replace("$" + code, symbol) }
    val path    = part.getName.replaceFirst(".*\\.", "").replace(simple, decoded).replace("$minus", "-")
    val name    = Code.replaceAllIn(path, code => Integer.parseInt(code.group(1), 16).toChar.toString)
    name.split('$').filterNot(word => word.forall(_.isDigit) && word != simple.stripSuffix("$")).lastOption.getOrElse("?")
  }

  private val TransactionStyle = Graph.style("transaction", "#f9c89b", "#c77b30")
  private val Styles           = List(
    Graph.style("aggregate", "#ffe08a", "#b8860b"),
    Graph.style("policy", "#d9c2f0", "#7e57b5"),
    Graph.style("view", "#bfe3b4", "#4a8b35"),
    Graph.style("capability", "#f7c0cb", "#c0566e")
  )

  /**
    * Evidence that a model lists `D`.
    */
  final class Lists[G, D] @publicInBinary private[puredomain] ()
  object Lists {
    // A macro, so that the error only says what isn't listed, without the details of the compiler's search.
    inline given lists: [G, D] => Lists[G, D] = ${ Macros.lists[G, D] }
  }

  /**
    * Evidence that an aggregate that reads a context of type `C` can be given an `X`.
    */
  final class Reads[C, X] @publicInBinary private[puredomain] (private[puredomain] val context: X <:< C)
  object Reads {
    // A macro, so that the error names the context.
    inline given reads: [C, X] => Reads[C, X] = ${ Macros.reads[C, X] }
  }
}
