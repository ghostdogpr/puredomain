package airport

import crucible.*

sealed trait User

final case class Passenger(name: String) extends User

case object Tower extends User

val CrucibleAir = Model(Schedule, Flight)(Departures, Dispatch, WeatherWatch, Announcements)
type CrucibleAir = CrucibleAir.type
