package puredomain.testkit.internal

import java.time.Instant

import scala.annotation.tailrec
import scala.collection.mutable
import scala.util.{Failure, Success}

import puredomain.{Decider, Step}
import puredomain.internal.Call

// The values to send around the limits of each number, and the first problem that the search met.
final class Limits(val values: Map[Place, List[BigInt]], val problem: Option[Explorer.Problem])

object Limits {
  private val rounds    = 2
  private val maxStates = 100
  private val maxTries  = 8000

  // A limit is the lower of two neighbouring values with different outcomes.
  def of(aggregate: Decider)(
    id: aggregate.Id,
    templates: List[Template[aggregate.AnyCommand]],
    contexts: List[aggregate.Context],
    fail: Explorer.Problem => Nothing
  ): Limits = {
    type Command = aggregate.AnyCommand
    type State   = aggregate.State
    type Send    = (command: Command, call: Call[aggregate.Context, aggregate.Id])
    type Visit   = (state: State, trace: List[(Send, State)])
    type Search  = (template: Template[Command], number: Number, limits: List[BigInt])
    val calls          = contexts.map(new Call(_, id, Instant.EPOCH))
    val initial: Visit = (aggregate.initial, Nil)
    var problem        = Option.empty[Explorer.Problem]

    def show(send: Send): String = Explorer.show(send.call.context, send.command)

    def problemOf(from: Visit, what: String, cause: Option[Throwable], last: String): Explorer.Problem =
      Explorer.Problem(what, cause, from.trace.reverse.map((send, after) => s"${show(send)} → $after") :+ last)

    def report(from: Visit, what: String, cause: Option[Throwable], last: => String): Unit = cause match {
      // Each of the larger numbers would fill the memory again.
      case Some(_: OutOfMemoryError) => fail(problemOf(from, what, cause, last))
      case _                         => problem = problem.orElse(Some(problemOf(from, what, cause, last)))
    }

    // Returns nothing if the command is rejected, and no state if it breaks a rule or throws.
    def run(from: Visit, send: Send): Option[Option[State]] =
      Decider.attempt(aggregate.run(from.state, send.call)(aggregate.request(id, send.command).decision.decide)) match {
        case Failure(error)  =>
          report(from, s"fails with $error", Some(error), show(send))
          Some(None)
        case Success(result) =>
          Option.when(result.outcome.isRight) {
            val broken = aggregate.brokenInvariants(Right(new Step(from.state, send.command, result.events, result.after, send.call)))
            broken.foreach(b => report(from, s"breaks ${b.rules}", b.cause, s"${show(send)} → ${result.after}"))
            Option.when(broken.isEmpty)(result.after)
          }
      }

    def reach(commands: List[Command]): List[Visit] = {
      val states  = mutable.LinkedHashMap(initial.state -> initial)
      val pending = mutable.Queue(initial)
      while (pending.nonEmpty && states.size < maxStates) {
        val from = pending.dequeue()
        for {
          command <- commands
          call    <- calls
          after   <- run(from, (command, call)).flatten
        } if (states.size < maxStates && !states.contains(after)) {
          val visit: Visit = (after, ((command, call), after) :: from.trace)
          states(after) = visit
          pending.enqueue(visit)
        }
      }
      states.values.toList
    }

    def build(search: Search, n: BigInt): Option[Command] =
      Decider.attempt(search.template.replace(search.number.place, n)) match {
        case Success(command) => command
        case Failure(error)   => fail(problemOf(initial, s"fails with $error", Some(error), s"${search.template.value} with $n"))
      }

    def find(search: Search, simple: List[(BigInt, Option[Command])])(
      from: Visit,
      call: Call[aggregate.Context, aggregate.Id]
    ): List[BigInt] = {
      def outcome(command: Option[Command]): Option[Boolean] = command.flatMap(command => run(from, (command, call))).map(_.nonEmpty)

      @tailrec def bisect(low: BigInt, high: BigInt, atLow: Option[Boolean]): BigInt =
        if (high - low == 1) low
        else {
          val middle = (low + high) >> 1
          if (outcome(build(search, middle)) == atLow) bisect(middle, high, atLow) else bisect(low, middle, atLow)
        }

      val results = simple.map((n, command) => (n, outcome(command))).sortBy(_._1)
      val changes = results.zip(results.drop(1)).filter { case ((_, atLow), (_, atHigh)) => atLow != atHigh }
      (changes.take(1) ++ changes.drop(1).takeRight(1)).map { case ((low, atLow), (high, _)) => bisect(low, high, atLow) }
    }

    def around(limits: List[BigInt]): List[BigInt] = limits.flatMap(limit => List(limit, limit + 1))

    // Each round goes further with the limits of the one before.
    @tailrec def go(round: Int, searches: List[Search], done: Set[(State, Call[aggregate.Context, aggregate.Id])]): List[Search] =
      if (round == 0 || searches.isEmpty) searches
      else {
        val visits = reach(templates.map(_.value) ++ searches.flatMap(s => around(s.limits).flatMap(build(s, _))))
        val tries  =
          visits.flatMap(visit => calls.map((visit, _))).filterNot((visit, call) => done((visit.state, call))).take(maxTries / searches.size)
        val next   = searches.map { search =>
          val simple = search.number.simple.map(n => (n, build(search, n)))
          val limits = search.limits ++ tries.flatMap(find(search, simple))
          (search.template, search.number, (limits.minOption ++ limits.maxOption).toList.distinct)
        }
        go(round - 1, next, done ++ tries.map((visit, call) => (visit.state, call)))
      }

    val searches = for {
      template <- templates
      number   <- template.numbers
    } yield (template, number, Nil)
    val values   = go(rounds, searches, Set.empty).groupMap(_.number.place)(s => around(s.limits) ++ List(s.number.min, s.number.max))
    new Limits(values.map((place, values) => (place, values.flatten.distinct.sortBy(_.abs))), problem)
  }
}
