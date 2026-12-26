package puredomain.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

import puredomain.runtime.Store.Key

// Runs the commands of each instance one at a time. A queue only exists while it has commands.
final private[runtime] class Queues {
  import Queues.*

  private val queues = new ConcurrentHashMap[Key, Queue]

  // Runs `command` with the turns of all `keys`.
  def run[A](keys: Set[Key])(command: => A): A = keys.toList match {
    // Most commands use one instance, and `runAll` would make them 25% slower in memory.
    case List(key) => join(key)(queue => hold(queue.line)(hold(queue.turn)(command)))
    case several   => runAll(several.sortBy(key => (key.name, key.id)))(command)
  }

  // Runs `command` before those that wait in line.
  def runNext[A](key: Key)(command: => A): A = join(key)(queue => hold(queue.turn)(command))

  // All take their turns in the same order, so that two never wait for each other. It takes no turn before it is the
  // first in every line, since `runNext` only waits for a turn. Nested calls for many keys would overflow the stack.
  private def runAll[A](keys: List[Key])(command: => A): A = {
    if (Thread.interrupted()) throw new InterruptedException
    val queues = keys.map(enter)
    val locks  = queues.map(_.line) ::: queues.map(_.turn)
    try {
      locks.foreach(_.lockInterruptibly())
      command
    } finally {
      locks.foreach(lock => if (lock.isHeldByCurrentThread) lock.unlock())
      keys.foreach(leave)
    }
  }

  private def join[A](key: Key)(wait: Queue => A): A = {
    val queue = enter(key)
    try wait(queue)
    finally leave(key)
  }

  private def enter(key: Key): Queue =
    queues.compute(key, (_, queue) => Option(queue).fold(Queue(1))(queue => queue.copy(size = queue.size + 1)))

  private def leave(key: Key): Unit =
    queues.computeIfPresent(key, (_, queue) => Option.when(queue.size > 1)(queue.copy(size = queue.size - 1)).orNull): Unit

  private def hold[A](lock: ReentrantLock)(command: => A): A = {
    lock.lockInterruptibly()
    try command
    finally lock.unlock()
  }
}

private object Queues {
  // Only the first command in line waits for its turn.
  final private case class Queue(size: Int, line: ReentrantLock = new ReentrantLock(true), turn: ReentrantLock = new ReentrantLock(true))
}
