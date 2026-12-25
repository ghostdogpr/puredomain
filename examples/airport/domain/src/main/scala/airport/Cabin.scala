package airport

final case class Seat(row: Int, letter: String)

object Seat {
  val all: Vector[Seat] = (1 to 10).toVector.flatMap(row => Vector("A", "B", "C", "D").map(Seat(row, _)))
}

final case class Cabin(seats: Vector[Seat], bookings: Map[Passenger, Seat] = Map.empty, standby: Vector[Passenger] = Vector.empty) {
  def free: Vector[Seat]                               = seats.filterNot(bookings.values.toSet)
  def isFull: Boolean                                  = free.isEmpty
  def passengers: Set[Passenger]                       = bookings.keySet ++ standby
  def isBookedBy(passenger: Passenger): Boolean        = bookings.contains(passenger)
  def isAwaitedBy(passenger: Passenger): Boolean       = standby.contains(passenger)
  def seatedSince(before: Cabin): Map[Passenger, Seat] = bookings -- before.bookings.keys
  def book(seat: Seat, passenger: Passenger): Cabin    = copy(bookings = bookings.updated(passenger, seat))
  def queue(passenger: Passenger): Cabin               = copy(standby = standby :+ passenger)
  def remove(leaving: Set[Passenger]): Cabin           = copy(bookings = bookings -- leaving, standby = standby.filterNot(leaving)).seatStandby

  private def seatStandby: Cabin = copy(bookings = bookings ++ standby.zip(free), standby = standby.drop(free.size))
}
