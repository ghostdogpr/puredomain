package fixtures

import puredomain.*

class ModelsSpec extends munit.FunSuite {
  test("a model is drawn in Mermaid with one arrow for each link, and an id for each name that another part has or that Mermaid can't read") {
    assertEquals(
      Model(Points, Task)(LastChange, `Add mail`, Keeper, Office.Mail).mermaid,
      """flowchart LR
        |  Points["Points<br><small>aggregate</small>"]:::aggregate
        |  Task["Task<br><small>aggregate</small>"]:::aggregate
        |  LastChange["LastChange<br><small>view</small>"]:::view
        |  s3{{"Add mail<br><small>policy</small>"}}:::policy
        |  Keeper{{"Keeper<br><small>policy</small>"}}:::policy
        |  Mail{{"Mail<br><small>policy</small>"}}:::policy
        |  s6(["Mail<br><small>capability</small>"]):::capability
        |  Later(["Later<br><small>capability</small>"]):::capability
        |  Points --> LastChange
        |  Task --> s3
        |  Task --> Keeper
        |  Task --> Mail
        |  s3 --> s6
        |  Keeper --> Task
        |  Keeper --> Later
        |  Mail --> s6
        |  classDef aggregate fill:#ffe08a,stroke:#b8860b,color:#1d1a16
        |  classDef policy fill:#d9c2f0,stroke:#7e57b5,color:#1d1a16
        |  classDef view fill:#bfe3b4,stroke:#4a8b35,color:#1d1a16
        |  classDef capability fill:#f7c0cb,stroke:#c0566e,color:#1d1a16""".stripMargin
    )
  }
}

object Office {
  object Mail extends Policy(fixtures.Mail) {
    val on = from(Task) { case (task, Task.Event.Added) => fixtures.Mail.write(task, "at the office") }
  }
}
