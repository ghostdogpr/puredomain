package shop.app

import shop.*
import zio.{Console, Ref, Task, ULayer, ZLayer}

import puredomain.CallKey
import puredomain.runtime.await

// A fake bank, in memory. It accepts every charge, and does each one once for an idempotency key, as a payment provider
// does.
final class Bank(done: Ref[Set[String]]) {
  def charge(reference: String, customer: String, cents: BigInt, idempotencyKey: String): Task[String] =
    once(idempotencyKey)(s"The bank charges $customer $cents cents for $reference.").as(s"pay-$reference")

  def refund(payment: String, idempotencyKey: String): Task[Unit] =
    once(idempotencyKey)(s"The bank refunds $payment.")

  private def once(key: String)(message: String): Task[Unit] =
    done.modify(keys => (!keys(key), keys + key)).flatMap(isNew => Console.printLine(message).when(isNew)).unit
}

object Bank {
  val layer: ULayer[Bank] = ZLayer(Ref.make(Set.empty[String]).map(Bank(_)))
}

final class BankPayments(bank: Bank) extends Payments {
  def charge(order: OrderId, customer: Customer, amount: Money)(using call: CallKey): Payment =
    Payment.Charged(bank.charge(order.value, customer.name, amount.cents, idempotencyKey = call.key).await)

  def refund(payment: String)(using call: CallKey): Unit =
    bank.refund(payment, idempotencyKey = call("refund").key).await
}
