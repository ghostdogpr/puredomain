package app

import fixtures.*

import puredomain.Model
import puredomain.runtime.Formats

type FormatsOf[M] = M match { case Model[g, w] => Formats[g, w] }

given FormatsOf[Loyalty.type]   = Formats.derived
given FormatsOf[Alarms.type]    = Formats.derived
given FormatsOf[Bank.type]      = Formats.derived
given FormatsOf[Parcels.type]   = Formats.derived
given FormatsOf[Faulty.type]    = Formats.derived
given FormatsOf[Refunding.type] = Formats.derived
