package crucible.testkit.internal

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

import crucible.{Call, Deadline, Decider, Step}
import crucible.internal.Members
import crucible.testkit.{explore, Exploration}

// Goes through the states breadth first, so that the first failure that it finds is the shortest.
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
    commands: List[aggregate.AnyCommand],
    contexts: List[aggregate.Context],
    maxStates: Int
  ): Exploration = boundary {
    // `last` is the command that failed after `path`, with the state that it led to if it has one.
    type Failed = (problem: String, cause: Option[Throwable], path: Path[aggregate.State], last: String)
    val initial    = aggregate.initial
    val sends      = (for {
      command <- commands
      context <- contexts
    } yield (aggregate.request(id, command), new Call(context, id, Instant.EPOCH))).toArray
    val title      = s"${Members.name(aggregate)} $id"
    val machine    = aggregate.machineOf
    // The invariants about a state hold in the known ones, so only the others are checked there.
    val invariants = aggregate.invariants
    val onSteps    = invariants.filterNot(_.isOnState)
    val seen       = new Paths(initial)
    var depth      = 0
    val moves      = machine.toList.flatMap(_.graph.transitions.flatMap(t => t.to.map((t.from, t.command, _))))
    // The transitions that no command has taken yet, which several threads remove.
    val missed     = ConcurrentHashMap.newKeySet[(String, String, String)]()
    moves.foreach(missed.add)

    def show(send: Int): String = {
      val (request, call) = sends(send)
      s"${Some(call.context).filterNot(_ == ()).fold("")(c => s"$c: ")}${request.command}"
    }

    def fail(problem: String, cause: Option[Throwable], commands: List[String]): Nothing = {
      val when   = if (commands.isEmpty) "in its initial state" else s"after ${plural(commands.size, "command")}"
      val report = s"$title $problem $when:" :: s"     $initial" :: commands.zipWithIndex.map((c, i) => s"  ${i + 1}. $c")
      boundary.break(Exploration(s"$title: fails.", isComplete = false, Some(report.mkString("\n")), cause))
    }

    // A `warning` says that the limit stopped the exploration before its end.
    def finish(how: String, warning: Option[String] = None): Nothing = {
      val states  = machine.toList.flatMap(m => m.graph.states.filterNot(seen.states.map(m.stateName).toSet))
      val missing = states.map(s => s"state $s") ++ moves.filter(missed.contains).map((from, by, to) => s"$from --$by--> $to")
      val never   = if (missing.isEmpty) "" else missing.mkString(" Never reached: ", ", ", ".")
      val summary = s"$title: reached ${plural(seen.size, "state")} with the supplied samples$how.$never${warning.fold("")(w => s"\n  Warning: $w")}"
      boundary.break(Exploration(summary, isComplete = warning.isEmpty, None))
    }

    // Sends each command to the state of `from`, and returns the paths that are the first to a state so far, or the first
    // failure. `start` is the order of the first command. The commands share what a decision reads and writes, since
    // allocating it for each one takes longer than most decisions.
    def follow(from: Path[aggregate.State], start: Long): Either[Failed, List[Path[aggregate.State]]] = boundary {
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
        Decider.attempt(aggregate.stored(request.decide)(using state, abort, call, events, deadlines)) match {
          case Failure(error) if error eq rejection => ()
          case Failure(error)                       => boundary.break(Left((s"fails with $error", Some(error), from, show(send))))
          case Success(_)                           =>
            val after = current
            if (!missed.isEmpty)
              machine.foreach(m => missed.remove((m.stateName(from.state), m.commandName(request.command), m.stateName(after))))
            val first = seen.add(after, from, start + send)
            firsts ++= first
            aggregate
              .brokenInvariants(
                Right(new Step(from.state, request.command, events.snapshot, after, call.read)),
                if (first.isEmpty) onSteps else invariants
              )
              .foreach(broken => boundary.break(Left((s"breaks ${broken.rules}", broken.cause, from, s"${show(send)} → $after"))))
        }
        send += 1
      }
      Right(firsts.toList)
    }

    var frontier = Vector(seen.root)
    var order    = 0L
    aggregate.brokenInvariants(Left(initial)).foreach(broken => fail(s"breaks ${broken.rules}", broken.cause, Nil))
    while (frontier.nonEmpty) {
      depth += 1
      val next = Vector.newBuilder[Path[aggregate.State]]
      var done = 0
      while (done < frontier.size) {
        // A batch is smaller near the limit, so that it goes at most 1% over it, or by the commands sent to one state. It
        // doesn't depend on the machine, so that the reports don't either.
        val batch   = (maxStates - seen.size).max(maxStates / 100).min(maxBatch)
        val paths   = frontier.slice(done, done + (batch / sends.length).max(1))
        val start   = order
        done += paths.size
        order += paths.size.toLong * sends.length
        val results = inParallel(paths.size)(i => follow(paths(i), start + i.toLong * sends.length))
        results.collectFirst { case Left(failed) => failed }.foreach { failed =>
          val before = failed.path.steps.map(path => s"${show((path.order % sends.length).toInt)} → ${path.state}")
          fail(failed.problem, failed.cause, before :+ failed.last)
        }
        next ++= seen.keep(results.map(_.getOrElse(Nil)))
        if (seen.size > maxStates)
          finish(
            s" within ${plural(depth, "command")}",
            Some(
              s"it stopped at the limit of ${plural(maxStates, "state")}, so it may have missed a broken rule. A higher maxStates or fewer samples go further."
            )
          )
      }
      frontier = next.result()
    }
    finish(s". No new states after ${plural(depth - 1, "command")}")
  }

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
    val aggregates                                  = Members.objects(TypeRepr.of[G]) { other =>
      report.errorAndAbort(
        s"The aggregates of the model are unknown here, since its type lists $other, which isn't an object: explore or check a model whose type lists the objects of its aggregates."
      )
    }
    def explore(aggregate: Term): Expr[Exploration] = aggregate.tpe.asType match {
      case '[d] => '{ ${ aggregate.asExprOf[d & Decider] }.explore($maxStates) }
    }
    Expr.ofList(aggregates.map(a => explore(Ref(a))))
  }
}
