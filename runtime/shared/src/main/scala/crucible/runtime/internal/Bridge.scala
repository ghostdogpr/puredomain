package crucible.runtime.internal

import java.util.concurrent.CompletableFuture

import scala.util.{Failure, Success, Try}

import kyo.compat.*

/**
  * Runs a policy's handling of an event on its own virtual thread. The handling hands each effect that it needs, such as a
  * send or the `Task` of a capability, to the fiber that runs the job, which runs it while the handling waits. Interrupting
  * the fiber interrupts the handling, and waits for it to end.
  */
private[runtime] object Bridge {

  private val current = new ThreadLocal[Handling[?]]

  /**
    * Runs `io` on the fiber of the handling that runs on this thread, and returns its outcome.
    */
  def run[A](io: CIO[A]): A = Option(current.get).fold {
    throw new IllegalStateException("An effect can only be awaited by a policy that a runtime runs.")
  }(_.run(io))

  /**
    * Runs `body` on its own virtual thread, and what it hands over meanwhile, until it returns.
    */
  def apply[A](body: () => A): CIO[A] = CIO.defer(new Handling[A]).flatMap { handling =>
    CIO.acquireReleaseWith(CIO.defer(Thread.ofVirtual().name("crucible-policy").start(() => handling.start(body))))(handling.stop)(_ =>
      handling.serve
    )
  }

  final private class Handling[A] {
    // What the handling hands over next: an effect that answers it and serves the next one, or its outcome once it returns.
    // The fiber renews it before it answers, so that the handling never hands over twice on one.
    @volatile private var next    = new CompletableFuture[CIO[A]]()
    @volatile private var stopped = false

    // Even a fatal error ends the handling, which the fiber would otherwise wait for.
    def start(body: () => A): Unit = {
      current.set(this)
      val outcome: Try[A] =
        try Success(body())
        catch { case error: Throwable => Failure(error) }
      next.complete(CIO.get(outcome)): Unit
    }

    // A handling that catches its interruption can't hand over anything else, and the fiber ends only once the handling has.
    def stop(thread: Thread): CIO[Unit] = CIO
      .defer {
        stopped = true
        thread.interrupt()
      }
      .flatMap(_ => CIO.blocking(thread.join()))

    def run[B](io: CIO[B]): B = {
      if (stopped) throw new InterruptedException("The policy's job was stopped.")
      val reply = new CompletableFuture[Try[B]]()
      next.complete(io.liftToTry.flatMap { outcome =>
        next = new CompletableFuture()
        reply.complete(outcome): Unit
        serve
      }): Unit
      awaitReply(reply).fold(error => throw error, identity)
    }

    // Only `stop` ends the wait, since a handling that stopped waiting could hand over again before the fiber renews `next`.
    // Another interruption is kept for the handling.
    private def awaitReply[B](reply: CompletableFuture[B]): B =
      try reply.get()
      catch {
        case _: InterruptedException if !stopped =>
          try awaitReply(reply)
          finally Thread.currentThread().interrupt()
      }

    // Called only on the fiber, once the body's thread has started or just after `next` is renewed.
    def serve: CIO[A] = {
      val asked = next
      CIO.fromCompletionStage(asked.thenRun(() => ())).flatMap(_ => asked.join())
    }
  }
}
