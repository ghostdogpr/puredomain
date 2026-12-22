---
layout: home

hero:
  name: "Crucible"
  text: "Business logic\nas plain code"
  tagline: A strict Scala DSL for writing business rules that are easy to read, with purity checked by the compiler.
  image:
    src: /crucible.svg
    alt: Crucible
  actions:
    - theme: brand
      text: Getting started
      link: /getting-started
    - theme: alt
      text: GitHub
      link: https://github.com/ghostdogpr/crucible

features:
  - title: Easy to read
    details: The code is concise and expressive, with no ceremony to distract you from the rules.
  - title: Strict by design
    details: The compiler rejects a rule that calls a database, or a query that changes data.
  - title: Finds broken rules
    details: You write what must always be true, and a test looks for the shortest way to break it.
  - title: Good for agents
    details: The DSL leaves them little room for shortcuts and makes their code easier to review.
---
