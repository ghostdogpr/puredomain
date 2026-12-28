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

import purelogic.{Abort, Reader, Writer}

import puredomain.{Decider, Model, Request, Step}
import puredomain.internal.{Call, Deadline}
import puredomain.internal.Members
import puredomain.testkit.{explore, Exploration, Sample}

// Goes through the states breadth first in each step, so that the first failure of a step is its shortest.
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
    // The transitions of a machine not taken yet, or else the commands not accepted yet. Several threads remove them.
    val missed     = ConcurrentHashMap.newKeySet[(String, String, String) | (Class[?], String)]()
    moves.foreach(missed.add)
    kinds.foreach(missed.add)

    def fail(problem: Problem): Nothing = {
      val when   = if (problem.commands.isEmpty) "in its initial state" else s"after ${plural(problem.commands.size, "command")}"
      val report = s"$title ${problem.what} $when:" :: s"     $initial" :: problem.commands.zipWithIndex.map((c, i) => s"  ${i + 1}. $c")
      boundary.break(Exploration(s"$title: fails.", isComplete = false, Some(report.mkString("\n")), problem.cause))
    }

    def finish(walks: List[Walk]): Exploration = {
      val names      = machine.iterator.flatMap(m => walks.iterator.flatMap(_.seen.states.map(m.stateName))).toSet
      val missing    = machine.toList.flatMap(_.graph.states.filterNot(names)).map(s => s"state $s") ++
        moves.filter(missed.contains).map((from, by, to) => s"$from --$by--> $to") ++ kinds.filter(missed.contains).map(_._2).distinct
      val never      = if (missing.isEmpty) "" else missing.mkString(s" Never ${if (machine.isEmpty) "accepted" else "reached"}: ", ", ", ".")
      val size       = walks.tails.collect { case walk :: others => walk.seen.states.count(state => !others.exists(_.seen.contains(state))) }.sum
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

      def problem(what: String, cause: Option[Throwable], from: Path[aggregate.State], last: String): () -> Problem =
        () => Problem(what, cause, from.steps.map(path => s"${show((path.order % sends.length).toInt)} → ${path.state}") :+ last)

      // Sends each command to the state of `from`, and returns the paths that are the first to a state so far, or the first
      // failure. `start` is the order of the first command. The commands share what a decision reads and writes, since
      // allocating it for each one takes longer than most decisions.
      def follow(from: Path[aggregate.State], start: Long): Either[() -> Problem, List[Path[aggregate.State]]] = boundary {
        val firsts    = mutable.ListBuffer.empty[Path[aggregate.State]]
        var send      = 0
        var current   = from.state
        val state     = new purelogic.State[aggregate.State] {
          def get                               = current
          def set(value: aggregate.State): Unit = current = value
        }
        val abort     = new Abort[Any] { def fail(e: Any): Nothing = throw rejection }
        val call      = new Reader[Call[aggregate.Context, aggregate.Id]] { def read = sends(send)._2 }
        val events    = new Log[aggregate.Event]
        val deadlines = new Log[Deadline[aggregate.AnyCommand]]

        while (send < sends.length) {
          val request = sends(send)._1
          current = from.state
          events.clear
          deadlines.clear
          Decider.attempt(request.decision.decide(using state, abort, call, events, deadlines)) match {
            case Failure(error) if error eq rejection => ()
            case Failure(error)                       => boundary.break(Left(problem(s"fails with $error", Some(error), from, show(send))))
            case Success(_)                           =>
              val after = current
              if (!missed.isEmpty) {
                val move = machine.fold(cases(send))(m => (m.stateName(from.state), m.commandName(request.command), m.stateName(after)))
                // `remove` can lock even when there is nothing to remove.
                if (missed.contains(move)) missed.remove(move): Unit
              }
              val first = seen.add(after, from, start + send)
              firsts ++= first
              aggregate
                .brokenInvariants(
                  Right(new Step(from.state, request.command, events.snapshot, after, call.read)),
                  if (first.isEmpty) onSteps else invariants
                )
                .foreach(broken => boundary.break(Left(problem(s"breaks ${broken.rules}", broken.cause, from, s"${show(send)} → $after"))))
          }
          send += 1
        }
        Right(firsts.toList)
      }

      var frontier            = Vector(seen.root)
      var order               = 0L
      var depth               = 0
      def isComplete: Boolean = seen.size <= limit
      while (frontier.nonEmpty && isComplete) {
        val next = Vector.newBuilder[Path[aggregate.State]]
        var done = 0
        while (done < frontier.size && isComplete) {
          // A batch is smaller near the limit, so that it goes at most 1% over it, or by the commands sent to one state. It
          // doesn't depend on the machine, so that the reports don't either.
          val batch   = (limit - seen.size).max(limit / 100).min(maxBatch)
          val paths   = frontier.slice(done, done + (batch / sends.length).max(1))
          val start   = order
          done += paths.size
          order += paths.size.toLong * sends.length
          val results = inParallel(paths.size)(i => follow(paths(i), start + i.toLong * sends.length))
          results.collectFirst { case Left(problem) => problem }.foreach(problem => fail(problem()))
          next ++= seen.keep(results.map(_.getOrElse(Nil)))
        }
        frontier = next.result()
        if (frontier.nonEmpty) depth += 1
      }
      (seen, depth, isComplete)
    }

    aggregate.brokenInvariants(Left(initial)).foreach(broken => fail(Problem(s"breaks ${broken.rules}", broken.cause, Nil)))
    val callers = Coverage.values.toList.map(coverage => (coverage, contexts.choose(coverage, _ => Nil)))
    val limits  = Limits.of(aggregate)(id, commands.templates, callers.flatMap(_._2).distinct, fail)
    val sends   = callers.map { (coverage, contexts) =>
      for {
        command <- commands.choose(coverage, limits.values.getOrElse(_, Nil)).distinct
        context <- contexts
      } yield (command, context)
    }
    val steps   = sends.zip(Nil :: sends).collect { case (step, before) if step.toSet != before.toSet => step }
    val walks   = steps.zipWithIndex.foldLeft(List.empty[Walk]) {
      case (walks, (step, i)) =>
        val requests = step.map((command, context) => (aggregate.request(id, command), new Call(context, id, Instant.EPOCH)))
        walk(requests.toArray, ((maxStates - walks.map(_.seen.size).sum) / (steps.size - i)).max(1)) :: walks
    }
    limits.problem.foreach(fail)
    finish(walks)
  }

  final case class Problem(what: String, cause: Option[Throwable], commands: List[String])

  // Two groups of commands can each have a case of the same name.
  private def kindOf(command: Any): (Class[?], String) = command match {
    case command: Product => (command.getClass, command.productPrefix)
    case command          => (command.getClass, Model.nameOf(command.getClass))
  }

  def show(context: Any, command: Any): String = s"${Some(context).filterNot(_ == ()).fold("")(c => s"$c: ")}$command"

  // The commands that lead to a state. `order` is the rank of the last one among all those that the exploration sends,
  // which also tells the command. A path is an entry of `Paths` itself, since an exploration keeps millions of them:
  // `next` is another one of the same bucket, and `parent` and `next` are null when there is none.
  final private class Path[S](val state: S, val parent: Path[S], val order: Long, val hash: Int) {
    var next: Path[S] = null
    // Whether a path of a lower order leads to the same state. It is only read once all the threads are done.
    var isReplaced    = false

    // The path to each state on the way, without the initial one.
    def steps: List[Path[S]] = List.unfold(this)(path => Option.when(path.parent != null)((path, path.parent))).reverse
  }

  // A hash table of the first path to each state. Several threads add to it at once, and the path of the lowest order wins,
  // whichever thread comes first. Equal states can differ, such as in the order of a map, so each path has its own.
  final private class Paths[S](initial: S) {
    val root          = new Path[S](initial, null, -1, initial.hashCode)
    private var table = new AtomicReferenceArray[Path[S]](1 << 16)
    private var count = 1
    table.set(bucket(root.hash), root)

    def size: Int = count

    def contains(state: S): Boolean = entries(bucket(state.hashCode)).exists(path => path.hash == state.hashCode && path.state == state)

    def states: Iterator[S] = Iterator.range(0, table.length).flatMap(entries).filterNot(_.isReplaced).map(_.state)

    // Returns nothing if a path of a lower order already leads to `state`.
    def add(state: S, parent: Path[S], order: Long): Option[Path[S]] = {
      val hash  = state.hashCode
      val index = bucket(hash)

      @tailrec def tryAdd(): Option[Path[S]] = {
        val head  = table.get(index)
        // The last one added is the first in the bucket, and has the lowest order.
        var known = head
        while (known != null && (known.hash != hash || known.state != state)) known = known.next
        if (known != null && known.order < order) None
        else {
          val path = new Path(state, parent, order, hash)
          path.next = head
          if (table.compareAndSet(index, head, path)) {
            if (known != null) known.isReplaced = true
            Some(path)
          } else tryAdd()
        }
      }
      tryAdd()
    }

    // Counts the states that `added` lead to, without the paths that a lower order has replaced since. No thread adds
    // paths meanwhile, so the table can grow.
    def keep(added: IndexedSeq[List[Path[S]]]): Vector[Path[S]] = {
      val kept = inParallel(added.size)(i => added(i).filterNot(_.isReplaced)).iterator.flatten.toVector
      count += kept.size
      while (count >= table.length) grow()
      kept
    }

    // Each bucket is split into two that no other bucket goes to, so the threads don't write to the same one.
    private def grow(): Unit = {
      val old = table
      table = new AtomicReferenceArray(old.length * 2)
      IntStream.range(0, old.length).parallel.forEach { index =>
        var path = old.get(index)
        while (path != null) {
          val next = path.next
          if (!path.isReplaced) {
            path.next = table.get(bucket(path.hash))
            table.set(bucket(path.hash), path)
          }
          path = next
        }
      }
    }

    private def entries(index: Int): Iterator[Path[S]] = Iterator.iterate(table.get(index))(_.next).takeWhile(_ != null)
    private def bucket(hash: Int): Int                 = (hash ^ (hash >>> 16)) & (table.length - 1)
  }

  // What PureLogic throws when a command is rejected. An exploration rejects millions of commands and ignores why, so it
  // throws the same one each time.
  private val rejection: Throwable =
    try boundary.break(())(using new boundary.Label[Unit])
    catch { case break: boundary.Break[?] => break }

  final private class Log[A] extends Writer[A] {
    type Snapshot = Vector[A]
    private var entries                          = Vector.empty[A]
    def write(a: A): Unit                        = entries = entries :+ a
    def writeAll(values: IterableOnce[A]^): Unit = entries = entries ++ values
    def clear: Unit                              = entries = Vector.empty
    def snapshot: Vector[A]                      = entries
    def rollback(to: Vector[A]): Unit            = entries = to
  }

  private def inParallel[A](size: Int)(f: Int => A): IndexedSeq[A] =
    IntStream.range(0, size).parallel.mapToObj(f(_)).toList.asScala.toIndexedSeq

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
    // Transactions are only sent.
    Expr.ofList(members.filter(_.termRef <:< TypeRepr.of[Decider]).map(a => explore(Ref(a))))
  }
}
