package airport.app

import java.time.{Duration, Instant}
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*

import airport.*
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import ox.timeout
import sttp.client4.*
import sttp.client4.jsoniter.asJsonOrFail

// The current weather from https://open-meteo.com, which is free and needs no key.
final class OpenMeteo extends Weather {
  import OpenMeteo.*

  private val http    = DefaultSyncBackend()
  private val reports = new ConcurrentHashMap[AirportCode, Report]

  def at(airport: Airport): Conditions = {
    val report = Option(reports.get(airport.code)).filter(_.isFresh).getOrElse(Report(ask(airport), Instant.now()))
    reports.put(airport.code, report): Unit
    report.conditions
  }

  private def ask(airport: Airport): Conditions = {
    val request = basicRequest
      .get(
        uri"https://api.open-meteo.com/v1/forecast?latitude=${airport.latitude}&longitude=${airport.longitude}&current=temperature_2m,weather_code,wind_gusts_10m"
      )
      .response(asJsonOrFail[Forecast])
    // The timeout of a request doesn't include its body.
    val current = timeout(5.seconds)(request.send(http)).body.current
    Conditions(sky(current.weather_code), current.temperature_2m.round.toInt, current.wind_gusts_10m.round.toInt)
  }
}

object OpenMeteo {
  final private case class Report(conditions: Conditions, at: Instant) {
    def isFresh: Boolean = Instant.now().isBefore(at.plus(Duration.ofMinutes(10)))
  }

  final private case class Forecast(current: Current)
  final private case class Current(temperature_2m: Double, weather_code: Int, wind_gusts_10m: Double)

  private given JsonValueCodec[Forecast] = JsonCodecMaker.make

  // The codes of the World Meteorological Organization.
  private def sky(code: Int): Sky =
    if (code >= 95) Sky.Thunder
    else if (code >= 85 || (code >= 71 && code <= 77)) Sky.Snow
    else if (code >= 51) Sky.Rain
    else if (code >= 45) Sky.Fog
    else if (code >= 2) Sky.Cloudy
    else Sky.Clear
}
