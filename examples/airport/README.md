# Blackbird Air

Blackbird Air is the departures of an airline, from Lisbon. A flight leaves every 30 seconds. You can book a seat, wait on standby when a flight is full, and board when the gate opens. Strong winds at the destination delay a flight, and a storm cancels it, with the real weather of the moment. The other passengers are simulated.

![The departures board, a boarding pass with its stamp, and the cabin of a flight that is boarding](screenshot.png)

## Model diagram

`BlackbirdAir.mermaid` returns this diagram. An aggregate sends its events to views and policies. A policy calls capabilities, and sends commands to aggregates.

```mermaid
flowchart LR
  Schedule["Schedule<br><small>aggregate</small>"]:::aggregate
  Flight["Flight<br><small>aggregate</small>"]:::aggregate
  Departures["Departures<br><small>view</small>"]:::view
  Dispatch{{"Dispatch<br><small>policy</small>"}}:::policy
  WeatherWatch{{"WeatherWatch<br><small>policy</small>"}}:::policy
  Announcements{{"Announcements<br><small>policy</small>"}}:::policy
  Weather(["Weather<br><small>capability</small>"]):::capability
  Notifications(["Notifications<br><small>capability</small>"]):::capability
  Schedule --> Dispatch
  Flight --> Departures
  Flight --> WeatherWatch
  Flight --> Announcements
  Dispatch --> Flight
  WeatherWatch --> Flight
  WeatherWatch --> Weather
  Announcements --> Notifications
  classDef aggregate fill:#ffe08a,stroke:#b8860b,color:#1d1a16
  classDef policy fill:#d9c2f0,stroke:#7e57b5,color:#1d1a16
  classDef view fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
  classDef capability fill:#f7c0cb,stroke:#c0566e,color:#1d1a16
```

## Flight diagram

`Flight.mermaid` returns this diagram of the commands that change the state of a flight. The final states are green. A [test](app/src/test/scala/airport/app/ReadmeSpec.scala) keeps both diagrams in sync with the code.

```mermaid
stateDiagram-v2
  direction LR
  [*] --> Unannounced
  Unannounced --> Open : Announce
  Open --> Cancelled : ReportWeather [conditions.isStorm]
  Open --> Boarding : StartBoarding
  Boarding --> GateClosed : CloseGate
  GateClosed --> Departed : Depart
  Departed --> [*]
  Cancelled --> [*]
  classDef active fill:#cfe2f7,stroke:#4a7fb5,color:#1d1a16
  classDef final fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
  class Unannounced, Open, Boarding, GateClosed active
  class Departed, Cancelled final
```

## Run it

You need JDK 21 or later, sbt and Node.js 22.12 or later. Run these commands from the **root of the repository**.

```console
$ npm --prefix examples/airport/web ci
$ npm --prefix examples/airport/web run build
$ sbt airportApp/run
```

Then open http://localhost:8080. The environment variable `PORT` changes the port. To work on the page, keep the server running and start `npm run dev` in [`web`](web).

The server keeps the airport in memory, so it starts empty each time. To keep it in Postgres, give the server the URL of an empty database:

```console
$ docker run --rm --detach --name blackbird-air --publish 127.0.0.1:5433:5432 --env POSTGRES_PASSWORD=air postgres:19-alpine
$ DATABASE_URL='jdbc:postgresql://localhost:5433/postgres?user=postgres&password=air' sbt airportApp/run
```

Stop the server while flights are open and start it again: the flights go on from where they were. What was due in the meantime, such as a gate to close, is done at once. `docker stop blackbird-air` deletes this database.

## Read the rules

Start with [`Flight`](domain/src/main/scala/airport/Flight.scala), the state machine of a flight, and [`Cabin`](domain/src/main/scala/airport/Cabin.scala), its seats and its standby list. [`Schedule`](domain/src/main/scala/airport/Schedule.scala) plans the flights, [`WeatherWatch`](domain/src/main/scala/airport/Weather.scala) asks for the weather, [`Announcements`](domain/src/main/scala/airport/Announcements.scala) tells the passengers, and [`Departures`](domain/src/main/scala/airport/Departures.scala) is the board. [`BlackbirdAir`](domain/src/main/scala/airport/BlackbirdAir.scala) puts them together.

The [stories](domain/src/test/scala/airport/AirportStories.scala) run these rules with a clock that the test moves. [`Flight.check()`](domain/src/test/scala/airport/AirportRules.scala) goes through every state of a small flight and checks the [invariants](domain/src/main/scala/airport/Flight.scala#L159-L185), such as "two passengers never have the same seat".

The [server](app/src/main/scala/airport/app) has the HTTP endpoints, the simulated passengers, and the calls to the weather and notification services.

## What the service would need without PureDomain

- **Two passengers want the last seat.** One [rule](domain/src/main/scala/airport/Flight.scala#L84) refuses the second one. Without PureDomain, this check and the write need a lock, a unique constraint, or a version of the row and a new attempt after a conflict.
- **A gate closes by itself.** The flight [schedules it](domain/src/main/scala/airport/Flight.scala#L121) when boarding starts. Without PureDomain, it needs a table of jobs that is written in the same transaction, and a process that runs them.
- **A flight is delayed when its boarding is already scheduled.** The flight [schedules the new time](domain/src/main/scala/airport/Flight.scala#L110), and a [rule](domain/src/main/scala/airport/Flight.scala#L118) refuses the old one. Without PureDomain, the old job has to be found and cancelled, or checked when it runs.
- **The weather service is down.** The policy [says how many times to try](domain/src/main/scala/airport/Weather.scala#L33), and passengers can book in the meantime. After the last attempt, the flight leaves on time. Without PureDomain, it needs a queue, with a count of the attempts and the time of the next one.
- **A notification is sent again after a failure.** Each passenger's message has [the same key](domain/src/main/scala/airport/Announcements.scala#L34) each time, so the notification service delivers it once. Without PureDomain, this key has to be made once and kept with the message.
- **The server restarts.** Nothing in the domain is about it: a flight is [saved with what it has scheduled](domain/src/main/scala/airport/Flight.scala#L76-L78) and the messages that it has to send. Without PureDomain, it needs a table for these messages, an outbox, and code that finds what was left undone.

## Credits

The weather comes from [Open-Meteo](https://open-meteo.com), under the [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) license. The land of the globe is from [Natural Earth](https://www.naturalearthdata.com).
