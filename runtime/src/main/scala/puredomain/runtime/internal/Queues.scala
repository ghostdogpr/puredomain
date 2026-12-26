package puredomain.runtime.internal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

// Runs the commands of each instance one at a time. A queue only exists while it has commands.
final private[runtime] class Queues[K] {
  import Queues.*

  private val queues = new ConcurrentHashMap[K, Queue]

  def run[A](key: K)(command: => A): A = join(key)(queue => hold(queue.line)(hold(queue.turn)(command)))

  // Runs `command` before those that wait in line.
  def runNext[A](key: K)(command: => A): A = join(key)(queue => hold(queue.turn)(command))

  private def join[A](key: K)(wait: Queue => A): A = {
    val queue = queues.compute(key, (_, queue) => Option(queue).fold(Queue(1))(queue => queue.copy(size = queue.size + 1)))
    try wait(queue)
    finally queues.computeIfPresent(key, (_, queue) => Option.when(queue.size > 1)(queue.copy(size = queue.size - 1)).orNull): Unit
  }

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
