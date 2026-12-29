package puredomain.runtime

import zio.{Task, Unsafe, ZIO}

extension [A](task: Task[A]) {

  /**
    * Runs a task inside a capability called by a [[ZioRuntime]] policy. The policy waits for the result and receives
    * failures and defects as exceptions. The task inherits the layer's fiber context. Closing the layer interrupts
    * it.
    */
  def await: A = {
    // Yield so the task cannot swallow this thread's shutdown interrupt. The layer may have been built
    // uninterruptibly.
    val exit = Unsafe.unsafe(unsafe ?=> Awaiting.runtime.get.unsafe.run((ZIO.yieldNow *> task).interruptible))
    // An interruption of a parallel fiber can hide the original defect in `squashTrace`.
    exit.foldExit(cause => throw cause.failureOption.fold(cause.keepDefects.getOrElse(cause))(_ => cause).squashTrace, identity)
  }
}

// Each layer can supply a different runtime.
private[runtime] object Awaiting {
  val runtime: ThreadLocal[zio.Runtime[Any]] =
    ThreadLocal.withInitial(() => throw new IllegalStateException("A Task can only be awaited by a policy that a ZioRuntime runs."))
}
