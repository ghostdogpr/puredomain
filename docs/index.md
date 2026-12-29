---
layout: home

hero:
  name: "PureDomain"
  text: "Business logic\nas plain code"
  tagline: "Readable&nbsp;by&nbsp;humans. Constrained&nbsp;for&nbsp;agents. Checked&nbsp;by&nbsp;PureDomain."
  image:
    src: /puredomain.svg
    alt: PureDomain
  actions:
    - theme: brand
      text: Core concepts
      link: /why-puredomain
    - theme: alt
      text: GitHub
      link: https://github.com/ghostdogpr/puredomain

features:
  - title: Readable by humans
    details: You write concise, expressive code that reads like your business rules. PureDomain handles storage and concurrency.
    link: /why-puredomain#what-does-a-command-do
  - title: Constrained for agents
    details: A small set of operations and strict compiler checks leave agents fewer ways to implement a feature incorrectly.
    link: /aggregates#commands-and-replies
  - title: Checked by PureDomain
    details: You describe what must always be true. PureDomain tries command sequences and shows you which ones break a rule.
    link: /getting-started#find-a-bug-the-example-missed
---
