package puredomain.internal

import scala.language.experimental.safe

import puredomain.Duration

final class Deadline[+C] private[puredomain] (val after: Duration, val command: C)
