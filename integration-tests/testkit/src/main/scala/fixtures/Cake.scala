package fixtures

import puredomain.*

// Its cases look into the values of a state, by position and by name.
object Cake extends StateMachine[Int, Unit] {
  final case class Address(street: String, floor: Option[Int])
  final case class Customer(name: String, address: Address)
  final case class Size(layers: Int, candles: Int, slices: Int)

  enum Payment {
    case Card(number: Int)
    case Invoice(days: Int)
  }

  object Even { def unapply(n: Int): Boolean = n % 2 == 0 }

  object Halves { def unapply(n: Int): Option[(half: Int)] = Option.when(n % 2 == 0)((half = n / 2)) }

  enum State {
    case Baked(customer: Customer, size: Size, payment: Payment)
    case Gone(note: String)
  }

  enum Command {
    case Carry, Deliver, Serve, Return, Taste, Remind, Share, Split
    case Light(candles: Int)
  }

  import Command.*
  import Payment.*
  import State.*

  val machine = states(Baked(Customer("ann", Address("Main Street", Some(3))), Size(2, 5, 8), Card(1))) {
    case Baked(customer @ Customer(_, Address(_, Some(floor))), _, _)                  => { case Carry => Gone(s"${customer.name}, floor $floor") }
    case Baked(customer = customer @ Customer(address = Address(floor = Some(floor)))) => { case Deliver => Gone(s"${customer.name}, floor $floor") }
    case Baked(size = Size(slices = 8, layers = layers))                               => { case Serve => Gone(s"$layers layers") }
    case Baked(_, Size(1 | 2, _, _), Card(_))                                          => { case Return => Gone("refunded") }
    case Baked(size = Size(layers = 0)) | Baked(size = Size(slices = 0))               => { case Taste => Gone("nothing left") }
    case Baked(payment = invoice: Invoice)                                             => { case Remind => Gone(s"due in ${invoice.days} days") }
    case Baked(size = Size(slices = Even()))                                           => { case Share => Gone("in two halves") }
    case Baked(size = Size(slices = Halves(half = half)))                              => { case Split => Gone(s"$half slices each") }
    case Baked(_, _, _)                                                                => { case Light(0) => state }
  }
}

val Bakery = Model(Cake)
