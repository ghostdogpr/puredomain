package puredomain.testkit.internal

import java.time.Instant

import scala.annotation.tailrec
import scala.collection.mutable
import scala.util.{Failure, Success}

import puredomain.Decider
import puredomain.internal.Call

final class Limits(val values: Map[Place, List[BigInt]], val problem: Option[Explorer.Problem])

object Limits {
  private val rounds    = 2
  private val maxStates = 100
  private val maxTries  = 8000
  private val maxTexts  = 101
  private val maxSends  = 800000
  private val maxExits  = 4096

  // The states of the search may already have them.
  private val firstTexts = Coverage.Each.texts.size

  // A limit is the lower of two neighbouring values with different outcomes.
  def of(aggregate: Decider)(
    id: aggregate.Id,
    templates: List[Template[aggregate.AnyCommand]],
    contexts: List[Template[aggregate.Context]],
    contextTemplates: List[Template[aggregate.Context]],
    fail: Explorer.Problem => Nothing
  ): Limits = {
    type Command  = aggregate.AnyCommand
    type State    = aggregate.State
    type Send     = (command: Command, call: Call[aggregate.Context, aggregate.Id])
    type Visit    = (state: State, trace: List[(Send, State)])
    type Search   = (template: Template[Command], number: Number, limits: List[BigInt])
    type Sequence = (kind: (Class[?], String), send: Int -> Option[(Command, aggregate.Context)])
    val calls          = contexts.map(context => new Call(context.value, id, Instant.EPOCH))
    val initial: Visit = (aggregate.initial, Nil)
    val decide         = Runner.of(aggregate)
    var problem        = Option.empty[Explorer.Problem]
    var sends          = 0
    val exits          = mutable.HashMap.empty[(Class[?], String), Int].withDefaultValue(0)

    def show(send: Send): String = Explorer.show(send.call.context, send.command)

    def problemOf(from: Visit, what: String, cause: Option[Throwable], last: String): Explorer.Problem =
      Explorer.Problem(what, cause, from.trace.reverse.map((send, after) => s"${show(send)} → $after") :+ last)

    def isShorter(from: Visit): Boolean = problem.forall(_.commands.size > from.trace.size + 1)

    def report(from: Visit, what: String, cause: Option[Throwable], last: => String): Unit = cause match {
      // Each of the larger numbers would fill the memory again.
      case Some(_: OutOfMemoryError) => fail(problemOf(from, what, cause, last))
      case _                         => if (isShorter(from)) problem = Some(problemOf(from, what, cause, last))
    }

    // Returns nothing if the command is rejected, and no state if it breaks a rule or throws.
    def run(from: Visit, send: Send): Option[Option[State]] =
      decide(from.state, aggregate.request(id, send.command), send.call).map {
        case Failure(error) =>
          report(from, s"fails with $error", Some(error), show(send))
          None
        case Success(step)  =>
          val broken = aggregate.brokenInvariants(Right(step))
          broken.foreach(b => report(from, s"breaks ${b.rules}", b.cause, s"${show(send)} → ${step.after}"))
          Option.when(broken.isEmpty)(step.after)
      }

    def follow(from: Visit, send: Send): Option[Visit] = run(from, send).flatten.map(after => (after, (send, after) :: from.trace))

    def sendsOf(commands: List[Template[Command]]): List[Send] = commands.flatMap(command => calls.map((command.value, _)))

    def reach(commands: List[Template[Command]]): List[Visit] = {
      val sends   = sendsOf(commands)
      val states  = mutable.LinkedHashMap(initial.state -> initial)
      val pending = mutable.Queue(initial)
      while (pending.nonEmpty && states.size < maxStates) {
        val from = pending.dequeue()
        for {
          send  <- sends
          visit <- follow(from, send)
        } if (states.size < maxStates && !states.contains(visit.state)) {
          states(visit.state) = visit
          pending.enqueue(visit)
        }
      }
      states.values.toList
    }

    def build(search: Search, n: BigInt): Option[Template[Command]] =
      Decider.attempt(search.template.replace(search.number.place, n)) match {
        case Success(command) => command
        case Failure(error)   => fail(problemOf(initial, s"fails with $error", Some(error), s"${search.template.value} with $n"))
      }

    def find(search: Search, simple: List[(BigInt, Option[Template[Command]])])(
      from: Visit,
      call: Call[aggregate.Context, aggregate.Id]
    ): List[BigInt] = {
      def outcome(command: Option[Template[Command]]): Option[Boolean] = command.flatMap(c => run(from, (c.value, call))).map(_.nonEmpty)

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

    def commandsOf(searches: List[Search]): List[Template[Command]] =
      templates ++ searches.flatMap(s => around(s.limits).flatMap(build(s, _)))

    @tailrec def go(round: Int, searches: List[Search], done: Set[(State, Call[aggregate.Context, aggregate.Id])]): List[Search] =
      if (round == 0 || searches.isEmpty) searches
      else {
        val visits = reach(commandsOf(searches))
        val tries  =
          visits.flatMap(visit => calls.map((visit, _))).filterNot((visit, call) => done((visit.state, call))).take(maxTries / searches.size)
        val next   = searches.map { search =>
          val simple = search.number.simple.map(n => (n, build(search, n)))
          val limits = search.limits ++ tries.flatMap(find(search, simple))
          (search.template, search.number, (limits.minOption ++ limits.maxOption).toList.distinct)
        }
        go(round - 1, next, done ++ tries.map((visit, call) => (visit.state, call)))
      }

    def variations(texts: List[Place]): List[List[Place]] = (Nil :: texts.map(List(_)) ::: List(texts)).distinct

    def textsAt(texts: List[Place], n: BigInt): Place => Option[BigInt] = place => Option.when(texts.contains(place))(n)

    val others = sendsOf(templates)

    // A rule may only be checked by another command, such as one that closes a batch of items. Each kind of command has its
    // own budget, so that one without a limit doesn't use all of it.
    def exit(kind: (Class[?], String), from: Visit): Unit =
      others.iterator.take(maxExits - exits(kind)).takeWhile(_ => isShorter(from)).foreach { send =>
        exits(kind) += 1
        run(from, send): Unit
      }

    @tailrec def repeat(sequence: Sequence, from: Visit, n: Int): Unit =
      if (n < maxTexts && sends < maxSends && isShorter(from)) {
        sends += 1
        val next = for {
          (command, context) <- sequence.send(n)
          visit              <- follow(from, (command, new Call(context, id, Instant.EPOCH)))
          if visit.state != from.state
        } yield visit
        if (n >= firstTexts) next.foreach(exit(sequence.kind, _))
        if (next.nonEmpty || n < firstTexts) repeat(sequence, next.getOrElse(from), n + 1)
      }

    val numbers   = for {
      template <- templates
      number   <- template.numbers
    } yield (template, number, Nil)
    val searches  = go(rounds, numbers, Set.empty)
    val values    = searches.groupMap(_.number.place)(s => around(s.limits) ++ List(s.number.min, s.number.max))
    val commands  = commandsOf(searches)
    // The first new text is enough to tell two sequences apart.
    val sequences = (for {
      command   <- commands
      context   <- contexts ++ contextTemplates
      inCommand <- variations(command.texts)
      inContext <- variations(context.texts)
      if inCommand.nonEmpty || inContext.nonEmpty
      sequence   = (n: Int) => command.make(textsAt(inCommand, n)).flatMap(c => context.make(textsAt(inContext, n)).map((c, _)))
      send      <- sequence(firstTexts)
    } yield ((Explorer.kindOf(command.value), sequence), send)).distinctBy(_._2).map(_._1)
    if (sequences.nonEmpty)
      for {
        visit    <- reach(commands)
        sequence <- sequences
      } repeat(sequence, visit, 0)
    new Limits(values.map((place, values) => (place, values.flatten.distinct.sortBy(_.abs))), problem)
  }
}
