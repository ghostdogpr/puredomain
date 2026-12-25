package airport

final case class AirportCode(value: String)

final case class Airport(code: AirportCode, city: String, latitude: BigDecimal, longitude: BigDecimal)

object Airport {
  val Hub = airport("LIS", "Lisbon", 38.77, -9.13)

  val destinations: Vector[Airport] = Vector(
    airport("CPT", "Cape Town", -33.97, 18.60),
    airport("NRT", "Tokyo", 35.76, 140.39),
    airport("GIG", "Rio de Janeiro", -22.81, -43.25),
    airport("ORD", "Chicago", 41.98, -87.90),
    airport("KEF", "Reykjavik", 63.99, -22.61),
    airport("DEL", "New Delhi", 28.57, 77.10),
    airport("PUQ", "Punta Arenas", -53.00, -70.85),
    airport("ATH", "Athens", 37.94, 23.95),
    airport("JFK", "New York", 40.64, -73.78),
    airport("WLG", "Wellington", -41.33, 174.81),
    airport("CAI", "Cairo", 30.12, 31.41),
    airport("YVR", "Vancouver", 49.19, -123.18),
    airport("DKR", "Dakar", 14.67, -17.07),
    airport("OSL", "Oslo", 60.19, 11.10),
    airport("EDI", "Edinburgh", 55.95, -3.37),
    airport("EZE", "Buenos Aires", -34.82, -58.54),
    airport("ICN", "Seoul", 37.46, 126.44),
    airport("MEX", "Mexico City", 19.44, -99.07),
    airport("NBO", "Nairobi", -1.32, 36.93),
    airport("SIN", "Singapore", 1.36, 103.99),
    airport("YYT", "St. John's", 47.62, -52.75),
    airport("DXB", "Dubai", 25.25, 55.36),
    airport("SYD", "Sydney", -33.95, 151.18)
  )

  private def airport(code: String, city: String, latitude: BigDecimal, longitude: BigDecimal) =
    Airport(AirportCode(code), city, latitude, longitude)
}
