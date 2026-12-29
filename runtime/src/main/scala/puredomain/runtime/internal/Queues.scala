package puredomain.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

import puredomain.runtime.Store.Key

// Work on the same key runs in arrival order. Idle queues are discarded.
final private[runtime] class Queues {
  import Queues.*

  private val queues = new ConcurrentHashMap[Key, Queue]

  def run[A](keys: Set[Key])(work: => A): A = keys.toList match {
    // Avoid allocating a collection of turns for the common single-instance command.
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

  // Acquire turns in a consistent order to avoid deadlocks. Recursion would overflow on large transactions.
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
