package shop.app

import java.util.concurrent.ConcurrentHashMap

import shop.*

import puredomain.CallKey

// A fake bank, in memory. It accepts every charge, and does each one once for an idempotency key, as a payment provider
// does.
final class Bank {
  private val done = ConcurrentHashMap.newKeySet[String]()

  def charge(reference: String, customer: String, cents: BigInt, idempotencyKey: String): String = {
    once(idempotencyKey)(s"The bank charges $customer $cents cents for $reference.")
    s"pay-$reference"
  }

  def refund(payment: String, idempotencyKey: String): Unit =
    once(idempotencyKey)(s"The bank refunds $payment.")

  private def once(key: String)(message: String): Unit =
    if (done.add(key)) println(message)
}

final class BankPayments(bank: Bank) extends Payments {
  def charge(order: OrderId, customer: Customer, amount: Money)(using call: CallKey): Payment =
    Payment.Charged(bank.charge(order.value, customer.name, amount.cents, idempotencyKey = call.key))

  def refund(payment: String)(using call: CallKey): Unit =
    bank.refund(payment, idempotencyKey = call("refund").key)
}
