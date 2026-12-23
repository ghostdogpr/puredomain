---
layout: home

hero:
  name: "Crucible"
  text: "Business logic\nas plain code"
  tagline: "Readable&nbsp;by&nbsp;humans. Constrained&nbsp;for&nbsp;agents. Checked&nbsp;by&nbsp;Crucible."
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
  - title: Readable by humans
    details: You write concise, expressive Scala that reads like the business rules themselves, with no infrastructure code in the way.
    link: /why-crucible#readable-code
  - title: Constrained for agents
    details: A small set of operations and strict compiler checks leave agents fewer ways to implement a feature incorrectly.
    link: /why-crucible#guardrails-for-ai-agents
  - title: Checked by Crucible
    details: You describe what must always be true. Crucible tries sample commands and reports the shortest sequence it finds that breaks a rule.
    link: /why-crucible#finding-bugs
---
