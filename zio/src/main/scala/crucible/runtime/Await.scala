package crucible.runtime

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
    * The `Task` runs with the ZIO runtime of the fiber that built the layer of [[ZioRuntime]], so it sees that fiber's
    * `FiberRef`s, and the policy waits for it. Closing the layer interrupts it. A failure or a defect of the `Task` is
    * thrown to the policy. It can only be called by a policy that a [[ZioRuntime]] runs.
    */
  def await: A = {
    // It yields first, since what would run on this thread could swallow its interruption, and `close` would wait for the `Task`. The
    // fiber that built the layer may not have been interruptible.
    val exit = Unsafe.unsafe(unsafe ?=> Awaiting.runtime.get.unsafe.run((ZIO.yieldNow *> task).interruptible))
    // A defect interrupts what runs in parallel with it, which `squashTrace` would throw instead.
    exit.foldExit(cause => throw cause.failureOption.fold(cause.keepDefects.getOrElse(cause))(_ => cause).squashTrace, identity)
  }
}

/**
  * The ZIO runtime with which the policy that runs on this thread awaits its `Task`s, which a [[ZioRuntime]] sets so that
  * the runtimes of two layers stay apart.
  */
private[runtime] object Awaiting {
  val runtime: ThreadLocal[zio.Runtime[Any]] =
    ThreadLocal.withInitial(() => throw new IllegalStateException("A Task can only be awaited by a policy that a ZioRuntime runs."))
}
