package puredomain.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

import puredomain.runtime.Store.Key

// Runs the work on each key one at a time, such as the commands of an instance or the changes of a view value, in the
// order in which it came. A queue only exists while it has work.
final private[runtime] class Queues {
  import Queues.*

  private val queues = new ConcurrentHashMap[Key, Queue]

  // Runs `work` with the turns of all `keys`.
  def run[A](keys: Set[Key])(work: => A): A = keys.toList match {
    // Most commands use one instance, and `runAll` would make them 25% slower in memory.
    case List(key) => runOne(key)(work)
    case several   => runAll(several.sortBy(key => (key.group, key.id)))(work)
  }

  private def runOne[A](key: Key)(work: => A): A = {
    val turn = enter(key).turn
    try {
      turn.lockInterruptibly()
      try work
      finally turn.unlock()
    } finally leave(key)
  }

  // All take their turns in the same order, so that two never wait for each other. Nested calls for many keys would
  // overflow the stack.
  private def runAll[A](keys: List[Key])(work: => A): A = {
    if (Thread.interrupted()) throw new InterruptedException
    val locks = keys.map(enter(_).turn)
    try {
      locks.foreach(_.lockInterruptibly())
      work
    } finally {
      locks.foreach(lock => if (lock.isHeldByCurrentThread) lock.unlock())
      keys.foreach(leave)
    }
  }

  private def enter(key: Key): Queue =
    queues.compute(key, (_, queue) => Option(queue).fold(Queue(1))(queue => queue.copy(size = queue.size + 1)))

  private def leave(key: Key): Unit =
    queues.computeIfPresent(key, (_, queue) => Option.when(queue.size > 1)(queue.copy(size = queue.size - 1)).orNull): Unit
}

private object Queues {
  final private case class Queue(size: Int, turn: ReentrantLock = new ReentrantLock(true))
}
