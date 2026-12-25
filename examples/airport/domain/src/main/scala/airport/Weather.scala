package airport

import puredomain.*

enum Sky {
  case Clear
  case Cloudy
  case Fog
  case Rain
  case Snow
  case Thunder
}

// The temperature is in Celsius, and the gusts are in km/h.
final case class Conditions(sky: Sky, temperature: Int, gusts: Int) {
  def isStorm: Boolean = sky == Sky.Thunder || gusts >= Conditions.StormGusts
  def isWindy: Boolean = gusts >= Conditions.StrongGusts
}

object Conditions {
  val StrongGusts = 45
  val StormGusts  = 75
}

trait Weather {
  def at(airport: Airport): Conditions
}

object Weather extends Capability[Weather]

// A flight that no weather is reported to leaves on time.
object WeatherWatch extends Policy(Weather, Flight) {
  override val retries = Retries(attempts = 3, first = 1.second, max = 2.seconds)

  val on = from(Flight) {
    case (flight, Flight.Event.WeatherRequested(destination)) =>
      send(Flight(flight, Flight.Command.ReportWeather(Weather.at(destination))), Tower)
  }

  override val onFailure = from(Flight) {
    case (_, Flight.Event.WeatherRequested(_)) => ()
  }
}
