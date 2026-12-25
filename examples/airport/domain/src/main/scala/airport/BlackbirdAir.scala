package airport

import puredomain.*

sealed trait User

final case class Passenger(name: String) extends User

case object Tower extends User

val BlackbirdAir = Model(Schedule, Flight)(Departures, Dispatch, WeatherWatch, Announcements)
type BlackbirdAir = BlackbirdAir.type
