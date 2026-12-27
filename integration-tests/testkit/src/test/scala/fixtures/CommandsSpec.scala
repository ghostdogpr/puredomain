package fixtures

import Account.{Command, Insufficient}

import puredomain.*
import puredomain.runtime.IdReuse
import puredomain.testkit.*

class CommandsSpec extends munit.FunSuite {
  private val alice = AccountId("alice")
  private val bob   = AccountId("bob")

  private def newBank() = TestRuntime(Bank)

  test("a command replies and keeps the state it leaves, which the test runtime reads, the initial state until then") {
    val runtime = newBank()
    assertEquals(runtime.state(Account, alice), Account.State(0, open = true))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10))), Right(10))
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
    assertEquals(runtime.send(Account(alice, Command.Deposit(5))), Right(15))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(3))), Right(12))
  }

  test("a rejected command leaves the state unchanged, even if it updated it before it was rejected") {
    val runtime = newBank()
    runtime.send(Account(alice, Command.Deposit(10)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(20))), Left(Insufficient(alice, 10)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(10))), Right(0))
  }

  test("each instance has its own state, and reads its own id") {
    val runtime = newBank()
    runtime.send(Account(alice, Command.Deposit(10)))
    runtime.send(Account(bob, Command.Deposit(1)))
    assertEquals(runtime.send(Account(bob, Command.Withdraw(5))), Left(Insufficient(bob, 1)))
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5))), Right(5))
  }

  test("each runtime has its own instances") {
    newBank().send(Account(alice, Command.Deposit(10)))
    assertEquals(newBank().send(Account(alice, Command.Deposit(1))), Right(1))
  }

  test("a command sent again with the same id returns its first outcome, a rejection included, and isn't applied again") {
    val runtime = newBank()
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5)), id = "1"), Left(Insufficient(alice, 0)))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10)), id = "2"), Right(10))
    assertEquals(runtime.send(Account(alice, Command.Deposit(10)), id = "2"), Right(10))
    runtime.advance(1000.days)
    assertEquals(runtime.send(Account(alice, Command.Withdraw(5)), id = "1"), Left(Insufficient(alice, 0)))
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
  }

  test("an id identifies one command of one instance") {
    val runtime                                   = newBank()
    runtime.send(Account(alice, Command.Deposit(10)), id = "1")
    val another: Either[Account.Closed.type, Int] = runtime.send(Account(bob, Command.Deposit(10)), id = "1")
    assertEquals(another, Right(10))
    val reuse                                     = intercept[IdReuse](runtime.send(Account(alice, Command.Withdraw(5)), id = "1"))
    assertEquals(reuse, IdReuse("Account", "AccountId(alice)", "1"))
    assertEquals(reuse.getMessage, "The id 1 was already used on Account AccountId(alice), for another command or with another context.")
    assertEquals(runtime.state(Account, alice), Account.State(10, open = true))
  }

  test("a command whose type is an alias in its aggregate has its first outcome when it is sent again with the same id") {
    val runtime = TestRuntime(Model(Safe))
    assertEquals(List.fill(2)(runtime.send(Safe("a", SafeCommand.Open(1234)), id = "1")), List.fill(2)(Left(Safe.WrongCode(1234))))
    assertEquals(List.fill(2)(runtime.send(Safe("a", SafeCommand.Close), id = "2")), List.fill(2)(Right(1)))
  }
}

enum SafeCommand[+A, +E] {
  case Open(code: Int) extends SafeCommand[Unit, Safe.WrongCode]
  case Close           extends SafeCommand[Int, Nothing]
}

object Safe extends Aggregate[String, Unit] {
  type State           = Int
  type Command[+E, +A] = SafeCommand[A, E]

  final case class WrongCode(code: Int)

  def initial: State = 0

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case SafeCommand.Open(code) => fail(WrongCode(code))
    case SafeCommand.Close      =>
      update(_ + 1)
      state
  }
}
