package puredomain.testkit.internal

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.stream.IntStream

import scala.annotation.tailrec
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.quoted.*
import scala.util.{boundary, Failure, Success}

import puredomain.{Decider, Model, Request}
import puredomain.internal.{Call, Members}
import puredomain.testkit.{explore, Exploration, Sample}

// Breadth-first search finds a shortest failing sequence within each search.
object Explorer {
  // How many commands several threads send at most before the limit of states is checked.
  private val maxBatch = 1 << 18

  def check(explorations: List[Exploration]): Unit = {
    explorations.foreach(e => println(e.summary))
    val failures = explorations.flatMap(_.failure)
    if (failures.nonEmpty) throw new AssertionError(failures.mkString("\n"), explorations.flatMap(_.cause).headOption.orNull)
  }

  def explore(aggregate: Decider)(
    id: aggregate.Id,
    commands: Sample[aggregate.AnyCommand],
    contexts: Sample[aggregate.Context],
    maxStates: Int
  ): Exploration = boundary {
    type Walk = (seen: Paths[aggregate.State], depth: Int, isComplete: Boolean)
    val initial    = aggregate.initial
    val title      = s"${Model.nameOf(aggregate.getClass)} $id"
    val machine    = aggregate.machineOf
    // The invariants about a state hold in the known ones, so only the others are checked there.
    val invariants = aggregate.invariants
    val onSteps    = invariants.filterNot(_.isOnState)
    val moves      = machine.toList.flatMap(_.graph.transitions.flatMap(t => t.to.map((t.from, t.command, _)))).distinct
    val kinds      = if (machine.isEmpty) commands.values.map(kindOf).distinct else Nil
    val missed     = ConcurrentHashMap.newKeySet[(String, String, String) | (Class[?], String)]()
    moves.foreach(missed.add)
    kinds.foreach(missed.add)

    def fail(problem: Problem): Nothing = {
      val when   = if (problem.commands.isEmpty) "in its initial state" else s"after ${plural(problem.commands.size, "command")}"
      val report = s"$title ${problem.what} $when:" :: s"     $initial" :: problem.commands.zipWithIndex.map((c, i) => s"  ${i + 1}. $c")
      boundary.break(Exploration(s"$title: fails.", isComplete = false, Some(report.mkString("\n")), problem.cause))
    }

    def finish(walks: List[Walk]): Exploration = {
      val names      = machine.iterator.flatMap(m => walks.iterator.flatMap(_.seen.paths.iterator.map(path => m.stateName(path.state)))).toSet
      val missing    = machine.toList.flatMap(_.graph.states.filterNot(names)).map(s => s"state $s") ++
        moves.filter(missed.contains).map((from, by, to) => s"$from --$by--> $to") ++ kinds.filter(missed.contains).map(_._2).distinct
      val never      = if (missing.isEmpty) "" else missing.mkString(s" Never ${if (machine.isEmpty) "accepted" else "reached"}: ", ", ", ".")
      val size       = walks.tails.collect { case walk :: others => walk.seen.paths.count(path => !others.exists(_.seen.contains(path))) }.sum
      val depth      = plural(walks.map(_.depth).maxOption.getOrElse(0), "command")
      val isComplete = walks.forall(_.isComplete)
      val end        = if (isComplete) s". No new states after $depth" else s" within $depth"
      val warning    =
        if (isComplete) ""
        else
          s"\n  Warning: the limit of ${plural(maxStates, "state")} stopped it early, so it may have missed a broken rule. A higher maxStates or fewer samples go further."
      Exploration(s"$title: reached ${plural(size, "state")} with the supplied samples$end.$never$warning", isComplete, None)
    }

    def walk(sends: Array[(Request[aggregate.type, Any, Any], Call[aggregate.Context, aggregate.Id])], limit: Int): Walk = {
      val seen  = new Paths(initial)
      val cases = sends.map((request, _) => kindOf(request.command))

      def show(send: Int): String = Explorer.show(sends(send)._2.context, sends(send)._1.command)

      // This path and the ones before it, except the initial state.
      def back(path: Path[aggregate.State]): Iterator[Path[aggregate.State]] =
        Iterator.iterate(path)(path => seen.paths((path.order / sends.length).toInt)).takeWhile(_.order >= 0)

      def problem(what: String, cause: Option[Throwable], from: Path[aggregate.State], last: String): () -> Problem =
        () => Problem(what, cause, back(from).map(path => s"${show((path.order % sends.length).toInt)} → ${path.state}").toList.reverse :+ last)

      def follow(index: Int): Either[() -> Problem, List[Path[aggregate.State]]] = boundary {
        val from   = seen.paths(index)
        val start  = index.toLong * sends.length
        val run    = Runner.of(aggregate)
        val firsts = mutable.ListBuffer.empty[Path[aggregate.State]]
        var send   = 0
        while (send < sends.length) {
          val (request, call) = sends(send)
          run(from.state, request, call) match {
            case None                 => ()
            case Some(Failure(error)) => boundary.break(Left(problem(s"fails with $error", Some(error), from, show(send))))
            case Some(Success(step))  =>
              if (!missed.isEmpty) {
                val move = machine.fold(cases(send))(m => (m.stateName(from.state), m.commandName(request.command), m.stateName(step.after)))
                // `remove` can lock even when there is nothing to remove.
                if (missed.contains(move)) missed.remove(move): Unit
              }
              val first = seen.add(step.after, start + send)
              firsts ++= first
              aggregate
                .brokenInvariants(Right(step), if (first.isEmpty) onSteps else invariants)
                .foreach(broken => boundary.break(Left(problem(s"breaks ${broken.rules}", broken.cause, from, s"${show(send)} → ${step.after}"))))
          }
          send += 1
        }
        Right(firsts.toList)
      }

      var done                = 0
      // The end of the paths with the same number of commands.
      var end                 = 0
      def isComplete: Boolean = seen.paths.size <= limit
      while (done < seen.paths.size && isComplete) {
        if (done == end) end = seen.paths.size
        // Use smaller batches near the limit to bound overshoot. A fixed batch policy keeps reports reproducible
        // across machines.
        val batch = (limit - seen.paths.size).max(limit / 100).min(maxBatch)
        val next  = (done + (batch / sends.length).max(1)).min(end)
        seen.keep(inParallel(done, next)(follow).flatMap(_.fold(problem => fail(problem()), identity)))
        done = next
      }
      (seen, seen.paths.lastOption.fold(0)(back(_).size), isComplete)
    }

    aggregate.brokenInvariants(Left(initial)).foreach(broken => fail(Problem(s"breaks ${broken.rules}", broken.cause, Nil)))
    def callers(coverage: Coverage, texts: List[Int]) = contexts.choose(coverage.copy(texts = texts), _ => Nil)
    // The search for limits tries other texts itself.
    val senders                                       = Coverage.values.flatMap(callers(_, Coverage.Each.texts)).distinctBy(_.value)
    val limits                                        = Limits.of(aggregate)(id, commands.templates, senders, contexts.templates, fail)
    val sends                                         = Coverage.values.map { coverage =>
      // A caller whose name is empty would multiply the states.
      val contexts = callers(coverage, coverage.texts.filter(_ >= 0))
      for {
        command <- commands.choose(coverage, limits.values.getOrElse(_, Nil)).map(_.value).distinct
        context <- contexts
      } yield (command, context.value)
    }
    val steps                                         = sends.zip(Nil :: sends).collect { case (step, before) if step.toSet != before.toSet => step }
    val walks                                         = steps.zipWithIndex.foldLeft(List.empty[Walk]) {
      case (walks, (step, i)) =>
        val requests = step.map((command, context) => (aggregate.request(id, command), new Call(context, id, Instant.EPOCH)))
        walk(requests.toArray, ((maxStates - walks.map(_.seen.paths.size).sum) / (steps.size - i)).max(1)) :: walks
    }
    limits.problem.foreach(fail)
    finish(walks)
  }

  final case class Problem(what: String, cause: Option[Throwable], commands: List[String])

  // Two groups of commands can each have a case of the same name.
  def kindOf(command: Any): (Class[?], String) = command match {
    case command: Product => (command.getClass, command.productPrefix)
    case command          => (command.getClass, Model.nameOf(command.getClass))
  }

  def show(context: Any, command: Any): String = s"${Some(context).filterNot(_ == ()).fold("")(c => s"$c: ")}$command"

  // The order of the final command gives the command and the path before it. Each path doubles as a hash bucket entry
  // to save space across millions of states.
  final private class Path[S](val state: S, val order: Long, val hash: Int) {
    var next: Path[S] = null
  }

  // The lowest command order wins regardless of thread scheduling. Keep each path's own state because equal maps can
  // iterate differently.
  final private class Paths[S](initial: S) {
    val paths         = mutable.ArrayBuffer.empty[Path[S]]
    private var table = new AtomicReferenceArray[Path[S]](1 << 16)
    keep(add(initial, -1))

    def contains(path: Path[S]): Boolean = first(path) != null

    def add(state: S, order: Long): Option[Path[S]] = {
      val hash  = state.hashCode
      val index = bucket(hash)

      @tailrec def tryAdd(): Option[Path[S]] = {
        val head  = table.get(index)
        // The last one added is the first in the bucket, and has the lowest order.
        val known = find(head, state, hash)
        if (known != null && known.order < order) None
        else {
          val path = new Path(state, order, hash)
          path.next = head
          if (table.compareAndSet(index, head, path)) Some(path) else tryAdd()
        }
      }
      tryAdd()
    }

    // Resize only after all writers finish and keep only the first path to each state.
    def keep(added: IterableOnce[Path[S]]): Unit = {
      paths ++= added.iterator.filter(path => first(path) eq path)
      while (paths.size >= table.length) grow()
    }

    private def first(path: Path[S]): Path[S] = find(table.get(bucket(path.hash)), path.state, path.hash)

    @tailrec private def find(path: Path[S], state: S, hash: Int): Path[S] =
      if (path == null || (path.hash == hash && path.state == state)) path else find(path.next, state, hash)

    // Each bucket is split into two that no other bucket goes to, so the threads don't write to the same one.
    private def grow(): Unit = {
      val old = table
      table = new AtomicReferenceArray(old.length * 2)
      IntStream.range(0, old.length).parallel.forEach { index =>
        var path = old.get(index)
        while (path != null) {
          val next = path.next
          if (!contains(path)) {
            path.next = table.get(bucket(path.hash))
            table.set(bucket(path.hash), path)
          }
          path = next
        }
      }
    }

    private def bucket(hash: Int): Int = (hash ^ (hash >>> 16)) & (table.length - 1)
  }

  private def inParallel[A](start: Int, end: Int)(f: Int => A): IndexedSeq[A] =
    if (end - start == 1) Vector(f(start)) else IntStream.range(start, end).parallel.mapToObj(f(_)).toList.asScala.toIndexedSeq

  private def plural(n: Int, what: String): String = if (n == 1) s"1 $what" else s"$n ${what}s"

  def model[G: Type](maxStates: Expr[Int])(using Quotes): Expr[List[Exploration]] = {
    import quotes.reflect.*
    val members                                     = Members.objects(TypeRepr.of[G]) { other =>
      report.errorAndAbort(
        s"The aggregates of the model are unknown here, since its type lists $other, which isn't an object: explore or check a model whose type lists the objects of its aggregates."
      )
    }
    def explore(aggregate: Term): Expr[Exploration] = aggregate.tpe.asType match {
      case '[d] => '{ ${ aggregate.asExprOf[d & Decider] }.explore($maxStates) }
    }
    Expr.ofList(members.filter(_.termRef <:< TypeRepr.of[Decider]).map(a => explore(Ref(a))))
  }
}
