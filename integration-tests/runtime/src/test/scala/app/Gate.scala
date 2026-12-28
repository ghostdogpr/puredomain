package app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

// Where a call of a runtime waits until a test opens it, or until the runtime is closed, which interrupts the call.
final class Gate(parties: Int) {
  def this() = this(1)

  private val reached = new CountDownLatch(parties)
  private val opened  = new CountDownLatch(1)

  def isReached: Boolean = reached.getCount == 0

  def waitUntilReached(): Unit = if (!reached.await(10, SECONDS)) throw new AssertionError(s"${reached.getCount} calls didn't reach the gate")

  def pass(): Unit = {
    reached.countDown()
    opened.await()
  }

  // Passes even if its thread is interrupted while it waits, as code that swallows the interruption does.
  def passInterrupted(): Unit =
    try pass()
    catch { case _: InterruptedException => () }

  def open(): Unit = opened.countDown()
}
