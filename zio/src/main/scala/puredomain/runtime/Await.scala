package puredomain.runtime

import zio.{Task, Unsafe, ZIO}

extension [A](task: Task[A]) {

  /**
    * Runs `task` and returns its result, in a capability that a policy calls:
    * {{{
    * final class ZioPayments(bank: Bank) extends Payments {
    *   def charge(order: OrderId, customer: Customer)(using call: CallKey): Payment =
    *     bank.charge(order.value, customer.name, call.key).await
    * }
    * }}}
    * The policy waits for `task`, and gets its failure or its defect as an exception. Closing the layer of the
    * [[ZioRuntime]] interrupts the task. The task runs with the ZIO runtime of the fiber that built this layer, so it
    * sees the `FiberRef`s of this fiber.
    *
    * Only a policy that a [[ZioRuntime]] runs can call it.
    */
  def await: A = {
    // Yielding first moves the task off this thread. Otherwise its code could swallow the interruption of the thread,
    // and `close` would wait for it. It is made interruptible, since the fiber that built the layer may not have been.
    val exit = Unsafe.unsafe(unsafe ?=> Awaiting.runtime.get.unsafe.run((ZIO.yieldNow *> task).interruptible))
    // A defect interrupts what runs in parallel with it, and `squashTrace` would throw this interruption instead of the
    // defect.
    exit.foldExit(cause => throw cause.failureOption.fold(cause.keepDefects.getOrElse(cause))(_ => cause).squashTrace, identity)
  }
}

// The ZIO runtime for the policy that runs on this thread. It isn't global, since two layers can have different ones.
private[runtime] object Awaiting {
  val runtime: ThreadLocal[zio.Runtime[Any]] =
    ThreadLocal.withInitial(() => throw new IllegalStateException("A Task can only be awaited by a policy that a ZioRuntime runs."))
}
