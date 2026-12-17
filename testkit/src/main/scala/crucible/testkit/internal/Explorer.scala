package crucible.testkit.internal

import scala.collection.mutable
import scala.quoted.*

import crucible.{Decider, Step, Subscriber}
import crucible.testkit.{explore, Exploration}

/**
  * Explores the states that an aggregate reaches, breadth first, and writes what the explorations and the test runtime
  * report.
  */
object Explorer {

  def check(explorations: List[Exploration]): Unit = {
    explorations.foreach(e => println(e.summary))
    val failures = explorations.flatMap(_.failure)
    if (failures.nonEmpty) throw new AssertionError(failures.mkString("\n"))
  }

  def explore(aggregate: Decider)(
    id: aggregate.Id,
    commands: List[aggregate.AnyCommand],
    contexts: List[aggregate.Context],
    upTo: Int
  ): Exploration = {
    type Taken = Step[aggregate.State, aggregate.AnyCommand, aggregate.Context]
    // A state first reached by `steps`, the latest first.
    final case class Reached(state: aggregate.State, steps: List[Taken])
    val initial = aggregate.initial
    val title   = s"${name(aggregate)} $id"
    val machine = aggregate.machineOf
    val seen    = mutable.HashSet(initial)
    val taken   = mutable.HashSet.empty[(String, String, String)]

    def fails(problem: String, steps: List[Taken]): String = {
      val lines = steps.zipWithIndex.map((s, i) => s"  ${i + 1}. ${caller(s.context).fold("")(c => s"$c: ")}${s.command} → ${s.after}")
      val when  = if (steps.isEmpty) "in its initial state" else s"after ${plural(steps.size, "command")}"
      (s"$title $problem $when:" :: s"     $initial" :: lines).mkString("\n")
    }

    // Tries a command in a state reached, keeps the state it leaves if it is new, and returns the problem it shows.
    def attempt(at: Reached, command: aggregate.AnyCommand, context: aggregate.Context, next: mutable.Growable[Reached]): Option[String] =
      aggregate.run(at.state, context, id)(aggregate.request(id, command).decide).toOption.flatMap { decided =>
        val step = Step(at.state, command, decided.after, context)
        machine.foreach(m => taken += ((m.stateName(at.state), m.commandName(command), m.stateName(decided.after))))
        if (seen.add(decided.after)) next += Reached(decided.after, step :: at.steps)
        Some(aggregate.broken(step)).filter(_.nonEmpty).map(n => fails(s"breaks ${rules(n)}", (step :: at.steps).reverse))
      }

    var frontier = List(Reached(initial, Nil))
    var depth    = 0
    var failure  = Some(aggregate.broken(initial)).filter(_.nonEmpty).map(n => fails(s"breaks ${rules(n)}", Nil))
    while (failure.isEmpty && frontier.nonEmpty && depth < upTo) {
      val next     = mutable.ListBuffer.empty[Reached]
      val attempts = for {
        from    <- frontier.iterator
        command <- commands.iterator
        context <- contexts.iterator
      } yield attempt(from, command, context, next)
      failure = attempts.collectFirst { case Some(problem) => problem }
      frontier = next.toList
      depth += 1
    }
    val reached  =
      if (frontier.isEmpty) s"all ${plural(seen.size, "state")}, within ${plural(depth - 1, "command")}"
      else s"${plural(seen.size, "state")} within ${plural(upTo, "command")}"
    val missed   = machine.toList.flatMap { m =>
      val states = seen.map(m.stateName)
      m.graph.states.filterNot(states).map(s => s"state $s") ++
        m.graph.transitions.flatMap(t => t.to.map((t.from, t.command, _))).distinct.filterNot(taken).map((from, by, to) => s"$from --$by--> $to")
    }
    val never    = if (missed.isEmpty) "" else missed.mkString(" Never reached: ", ", ", ".")
    Exploration(failure.fold(s"$title: $reached.$never")(_ => s"$title: fails."), failure)
  }

  // The name of an object that a model lists, such as Inventory, or of a capability's trait.
  def name(member: Decider | Subscriber): String = name(member.getClass)
  def name(named: Class[?]): String              = named.getName.stripSuffix("$").split("[.$]").lastOption.getOrElse("?")

  // The names of the rules that broke, quoted.
  def rules(names: List[String]): String = names.map(n => s"\"$n\"").mkString(" and ")

  // Who sent a command, unless the aggregate reads no context.
  def caller(context: Any): Option[Any] = Some(context).filterNot(_ == ())

  private def plural(n: Int, what: String): String = if (n == 1) s"1 $what" else s"$n ${what}s"

  // The aggregates of a model are the singletons in the union that it lists. Any other type, such as an abstract one,
  // would make the exploration check nothing, so it is an error.
  def model[G: Type](upTo: Expr[Int])(using Quotes): Expr[List[Exploration]] = {
    import quotes.reflect.*
    def members(t: TypeRepr): List[Expr[Exploration]] = t.dealias match {
      case AnnotatedType(a, _)                                          => members(a)
      case AndType(a, b)                                                => members(a) ++ members(b)
      case OrType(a, b)                                                 => members(a) ++ members(b)
      // An object that a model lists comes as its module class.
      case one if one.typeSymbol.flags.is(Flags.Module)                 => List(explore(Ref(one.typeSymbol.companionModule)))
      // The bound Model.Member[C] that a model adds to the union.
      case bound if bound.typeSymbol == TypeRepr.of[Decider].typeSymbol => Nil
      case other                                                        =>
        report.errorAndAbort(
          s"The aggregates of the model are unknown here, since its type lists ${other.show(using Printer.TypeReprShortCode)}, which isn't an object: explore or check a model whose type lists the objects of its aggregates."
        )
    }
    def explore(aggregate: Term): Expr[Exploration]   = aggregate.tpe.asType match {
      case '[d] => '{ ${ aggregate.asExprOf[d & Decider] }.explore($upTo) }
    }
    Expr.ofList(members(TypeRepr.of[G]))
  }
}
