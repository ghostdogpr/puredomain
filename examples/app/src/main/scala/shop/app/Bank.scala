package shop.app

import java.util.concurrent.ConcurrentHashMap

import shop.*

import crucible.CallKey

/**
  * A fake bank, in memory, that accepts every charge and does it once for each idempotency key, as a payment provider does.
  */
final class Bank {
  private val charges = new ConcurrentHashMap[String, String]
  private val refunds = ConcurrentHashMap.newKeySet[String]()

  def charge(reference: String, customer: String, cents: BigInt, idempotencyKey: String): String =
    charges.computeIfAbsent(
      idempotencyKey,
      _ => {
        println(s"The bank charges $customer $cents cents for $reference.")
        s"pay-$reference"
      }
    )

  def refund(payment: String, idempotencyKey: String): Unit =
    if (refunds.add(idempotencyKey)) println(s"The bank refunds $payment.")
}

/**
  * The shop's payments, through the bank.
  */
final class BankPayments(bank: Bank) extends Payments {
  def charge(order: OrderId, customer: Customer, amount: Money)(using call: CallKey): Payment =
    Payment.Charged(bank.charge(order.value, customer.name, amount.cents, idempotencyKey = call.key))

  def refund(payment: String)(using call: CallKey): Unit = bank.refund(payment, idempotencyKey = call.key)
}
