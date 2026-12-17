package crucible.runtime

import kyo.compat.CIO
import zio.Task

import crucible.runtime.internal.Bridge

extension [A](task: Task[A]) {

  /**
    * Runs `task` and returns its result, in a capability that a policy calls:
    * {{{
    * final class ZioPayments(bank: Bank) extends Payments {
    *   def charge(order: OrderId, customer: Customer)(using call: CallContext): Payment =
    *     bank.charge(order.value, customer.name, call.key).await
    * }
    * }}}
    * The `Task` runs on the fiber of the policy's job, so it sees that fiber's `FiberRef`s and stops when the fiber is
    * interrupted. A failure or a defect of the `Task` is thrown to the policy. It can only be called by a policy that a
    * runtime runs.
    */
  def await: A = Bridge.run(CIO.lift(task.absorb))
}
