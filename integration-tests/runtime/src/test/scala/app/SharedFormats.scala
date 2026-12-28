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

given FormatsOf[Banks.type]   = Formats.derived
given FormatsOf[Banking.type] = Formats.derived
given FormatsOf[Cells.type]   = Formats.derived

given FormatsOf[SnapshotsSpec.Meters.type]    = Formats.derived
given FormatsOf[RebuildSpec.NoView.type]      = Formats.derived
given FormatsOf[RebuildSpec.First.type]       = Formats.derived
given FormatsOf[RebuildSpec.Newer.Model.type] = Formats.derived

given FormatsOf[Restaurant.type]      = Formats.derived
given FormatsOf[FillSpec.Diner.type]  = Formats.derived
given Formats[Bill.type, Income.type] = Formats.derived
given Formats[Bill.type, Visits.type] = Formats.derived

given FormatsOf[PayingOnce.type]                     = Formats.derived
given quick: FormatsOf[Quick.Refunding.type]         = Formats.derived
given careful: FormatsOf[Careful.Refunding.type]     = Formats.derived
given unsure: FormatsOf[Unsure.Refunding.type]       = Formats.derived
given rewarding: FormatsOf[Rewarding.Refunding.type] = Formats.derived
given hourly: FormatsOf[Hourly.Refunding.type]       = Formats.derived
