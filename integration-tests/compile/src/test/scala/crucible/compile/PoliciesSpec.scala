package crucible.compile

import Snippets.{aggregate, lineOf, Error}

class PoliciesSpec extends CompileSuite {

  private def policy(react: String, caps: String = "Payments", members: String = "", context: String = "Unit"): String =
    aggregate(
      decide = "emit(Event.Added(amount)); state.value",
      members = "enum Event { case Added(amount: Int) }",
      context = context
    ) +
      s"""
         |trait Payments { def charge(counter: String)(using CallKey): Int }
         |object Payments extends Capability[Payments]
         |
         |trait Mail { def write(text: String)(using CallKey): Unit }
         |object Mail extends Capability[Mail]
         |
         |object Billing extends Policy[$caps] {
         |  $members
         |  val on = from(Counter) {
         |    case (counter, Counter.Event.Added(amount)) => $react
         |  }
         |}
         |
         |val Billed = Model(Counter)(Billing)
         |""".stripMargin

  test("a policy calls the capabilities that its header names, and sends commands whose rejections it matches") {
    assertCompiles(policy("send(Counter(counter, Counter.Command.Add(Payments.charge(counter))), ())"))
    assertCompiles(policy("Mail.write(Payments.charge(counter).toString)", caps = "(Payments, Mail)"))
    // A method that the cases share can call capabilities and send commands.
    assertCompiles(
      policy(
        "charge(counter): Unit",
        caps = "(Payments, Mail)",
        members = """private def charge(counter: String): Handling[Either[Counter.Closed, Int]] = {
                    |    Mail.write("charged")(using key("again"))
                    |    send(Counter(counter, Counter.Command.Add(Payments.charge(counter))), ())
                    |  }""".stripMargin
      )
    )
    assertCompiles(
      policy(
        "send(Counter(counter, Counter.Command.Add(1)), ()) match { case Left(_: Counter.Closed) => (); case Right(_) => () }",
        caps = "Unit"
      )
    )
  }

  test("a policy gives a call or a send its own key") {
    val add  = "send(Counter(counter, Counter.Command.Add(1))"
    for (own <- List("key(\"again\")", "key(key.key)", "CallKey(\"again\")"))
      assertCompiles(policy(s"Payments.charge(counter)(using $own): Unit; $add)(using $own); $add, ())(using $own)"))
    val code = policy("()", members = "def once = key")
    assertErrors(code, Error(lineOf(code, "def once"), "key can only be used inside a policy."))
  }

  test("a method that the cases share can leave out the type of the rejections of its send, but not the send") {
    def add(body: String) = policy("add(counter)", members = s"private def add(counter: String): Handling[Either[?, Int]] = $body")
    assertCompiles(add("send(Counter(counter, Counter.Command.Add(1)))"))
    assertFails(
      add("Counter(counter, Counter.Command.Add(1))"),
      "Found:    crucible.Request[snippet.Counter.type, snippet.Counter.Closed, Int]\nRequired: Either[?, Int]"
    )
  }

  test("a policy can't reach anything but its capabilities") {
    val prints = policy("println(amount)")
    assertErrors(
      prints,
      Error(lineOf(prints, "println"), "Cannot refer to method println in object Predef from safe code since it is tagged @rejectSafe")
    )
    val writes = policy("Mail.write(counter)")
    assertErrors(
      writes,
      Error(lineOf(writes, "Mail.write"), "Mail can only be used in the cases of a policy that names it in its header, as in Policy[Mail].")
    )
    // A runtime would only look for one of the two.
    val both   = policy("Mail.write(counter)", caps = "Payments & Mail")
    assertErrors(
      both,
      Error(lineOf(both, "Mail.write"), "Mail can only be used in the cases of a policy that names it in its header, as in Policy[Mail].")
    )
  }

  test("a capability whose trait has type parameters fails where it is called") {
    val code = policy("if (Lookup.find(counter).isEmpty) ()", caps = "Lookup[String]") +
      "trait Lookup[A] { def find(key: String)(using CallKey): A }\nobject Lookup extends Capability[Lookup[String]]\n"
    assertErrors(
      code,
      Error(
        lineOf(code, "Lookup.find"),
        "The capability Lookup[String] has type arguments, but a runtime finds a capability by its class alone. Declare its trait without type parameters."
      )
    )
  }

  test("a call of a method that a capability doesn't have fails where it is written") {
    val typo = policy("Payments.chrage(counter): Unit")
    assertErrors(
      typo,
      Error(
        lineOf(typo, "Payments.chrage"),
        "value chrage is not a member of object snippet.Payments.\nAn extension method was tried, but could not be fully constructed:\n\n    crucible.Capability.forward[snippet.Payments](snippet.Payments)"
      )
    )
  }

  test("a policy can't take the cases of one that names other capabilities") {
    val code = policy("()") + "object Copied extends Policy[Unit] { val on = Billing.on }"
    assertErrors(
      code,
      Error(
        lineOf(code, "object Copied"),
        "Found:    (snippet.Billing.on : crucible.Subscriber.Sources[snippet.Billing.Source])\nRequired: crucible.Subscriber.Sources[snippet.Copied.Source]"
      )
    )
  }

  test("a case can't return a command that it doesn't send") {
    assertFails(
      policy("Counter(counter, Counter.Command.Add(1))"),
      "Found:    crucible.Request[snippet.Counter.type, snippet.Counter.Closed, Int]\nRequired: Unit | Either[Any, Any]"
    )
  }

  test("a policy sends a command without a context only when its aggregate reads none, with Unit") {
    val add      = "send(Counter(counter, Counter.Command.Add(1)))"
    assertCompiles(policy(add))
    val customer = policy(add, context = "Customer")
    assertErrors(
      customer,
      Error(lineOf(customer, add), "The aggregate or state machine reads a Customer as its context, so send this with one.")
    )
  }

  test("a method of a capability is only given a key inside a policy") {
    val code = policy("()") + "def pay(payments: Payments) = payments.charge(\"a\")\n"
    assertErrors(code, Error(lineOf(code, "def pay"), "This can only be called inside a policy, which gives it a CallKey."))
  }

  test("a command is only sent inside a policy's cases") {
    for (own <- List("", "(using CallKey(\"again\"))")) {
      val code = policy("()", members = s"def once = send(Counter(\"a\", Counter.Command.Add(1)), ())$own")
      assertErrors(code, Error(lineOf(code, "def once"), "send can only be called inside a policy."))
    }
  }
}
