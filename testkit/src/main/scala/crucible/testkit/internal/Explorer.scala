package crucible.testkit.internal

import java.time.Instant

import scala.collection.mutable
import scala.quoted.*
import scala.util.{boundary, Failure, Success}

import crucible.{Call, Decider, Step}
import crucible.internal.Members
import crucible.testkit.{explore, Exploration}

// Goes through the states breadth first, so that the first failure that it finds is the shortest.
object Explorer {
  // Limits how many states an exploration keeps in memory.
  private val limit = 1000000

  def check(explorations: List[Exploration]): Unit = {
    explorations.foreach(e => println(e.summary))
    val failures = explorations.flatMap(_.failure)
    if (failures.nonEmpty) throw new AssertionError(failures.mkString("\n"), explorations.flatMap(_.cause).headOption.orNull)
  }

  def explore(aggregate: Decider)(
    id: aggregate.Id,
    commands: List[aggregate.AnyCommand],
    contexts: List[aggregate.Context],
    upTo: Int
  ): Exploration = boundary {
    // The commands that lead to a state, the latest first. A long exploration keeps millions of these, so they only
    // have what a report shows.
    type Path = List[(command: aggregate.AnyCommand, context: aggregate.Context, after: aggregate.State)]
    val initial = aggregate.initial
    val calls   = contexts.map(new Call(_, id, Instant.EPOCH))
    val title   = s"${Members.name(aggregate)} $id"
    val machine = aggregate.machineOf
    val seen    = mutable.HashSet(initial)
    var depth   = 0
    // The transitions that no command has taken yet. The set keeps the order of the graph.
    val missed  = mutable.LinkedHashSet.from(machine.toList.flatMap(_.graph.transitions.flatMap(t => t.to.map((t.from, t.command, _)))))

    def show(command: aggregate.AnyCommand, context: aggregate.Context): String =
      s"${Some(context).filterNot(_ == ()).fold("")(c => s"$c: ")}$command"

    // `path` leads to the problem, and `last` is a command that failed after it.
    def fail(problem: String, cause: Option[Throwable], path: Path, last: Option[String] = None): Nothing = {
      val commands = path.reverse.map(s => s"${show(s.command, s.context)} → ${s.after}") ++ last
      val when     = if (commands.isEmpty) "in its initial state" else s"after ${plural(commands.size, "command")}"
      val report   = s"$title $problem $when:" :: s"     $initial" :: commands.zipWithIndex.map((c, i) => s"  ${i + 1}. $c")
      boundary.break(Exploration(s"$title: fails.", isComplete = false, Some(report.mkString("\n")), cause))
    }

    def checkInvariants(reached: Either[aggregate.State, aggregate.AnyStep], path: => Path): Unit =
      aggregate.brokenInvariants(reached).foreach(broken => fail(s"breaks ${broken.rules}", broken.cause, path))

    // A `warning` says which limit stopped the exploration before its end.
    def finish(how: String, warning: Option[String] = None): Nothing = {
      val states  = machine.toList.flatMap(m => m.graph.states.filterNot(seen.map(m.stateName)))
      val missing = states.map(s => s"state $s") ++ missed.iterator.map((from, by, to) => s"$from --$by--> $to")
      val never   = if (missing.isEmpty) "" else missing.mkString(" Never reached: ", ", ", ".")
      val summary = s"$title: reached ${plural(seen.size, "state")} with the supplied samples$how.$never${warning.fold("")(w => s"\n  Warning: $w")}"
      boundary.break(Exploration(summary, isComplete = warning.isEmpty, None))
    }

    // `more` tells how to reach more states than the limit allows.
    def stop(limit: String, more: String): Nothing =
      finish(
        s" within ${plural(depth, "command")}",
        Some(s"it stopped at the limit of $limit, so it may have missed a broken rule. $more.")
      )

    var frontier = List[Path](Nil)
    checkInvariants(Left(initial), Nil)
    while (depth < upTo) {
      depth += 1
      val known = seen.size
      val next  = mutable.ListBuffer.empty[Path]
      frontier.foreach { path =>
        val before = path.headOption.fold(initial)(_.after)
        for {
          command <- commands
          call    <- calls
        } Decider.attempt(aggregate.run(before, call)(aggregate.request(id, command).decide)) match {
          case Failure(error)                               => fail(s"fails with $error", Some(error), path, Some(show(command, call.context)))
          case Success(decision) if decision.outcome.isLeft => ()
          case Success(decided)                             =>
            def longer: Path = (command = command, context = call.context, after = decided.after) :: path
            if (missed.nonEmpty) machine.foreach(m => missed -= ((m.stateName(before), m.commandName(command), m.stateName(decided.after))))
            // Nothing follows the last command, so the paths to the states that it reaches, often most of them, aren't kept.
            if (seen.add(decided.after) && depth < upTo) next += longer
            checkInvariants(Right(new Step(before, command, decided.events, decided.after, call)), longer)
            if (seen.size == limit) stop(plural(limit, "state"), "Fewer samples go further")
        }
      }
      frontier = next.toList
      if (seen.size == known) finish(s". No new states after ${plural(depth - 1, "command")}")
    }
    stop(s"${plural(upTo, "command")} in a row", "A higher upTo goes further")
  }

  private def plural(n: Int, what: String): String = if (n == 1) s"1 $what" else s"$n ${what}s"

  def model[G: Type](upTo: Expr[Int])(using Quotes): Expr[List[Exploration]] = {
    import quotes.reflect.*
    val aggregates                                  = Members.objects(TypeRepr.of[G]) { other =>
      report.errorAndAbort(
        s"The aggregates of the model are unknown here, since its type lists $other, which isn't an object: explore or check a model whose type lists the objects of its aggregates."
      )
    }
    def explore(aggregate: Term): Expr[Exploration] = aggregate.tpe.asType match {
      case '[d] => '{ ${ aggregate.asExprOf[d & Decider] }.explore($upTo) }
    }
    Expr.ofList(aggregates.map(a => explore(Ref(a))))
  }
}
