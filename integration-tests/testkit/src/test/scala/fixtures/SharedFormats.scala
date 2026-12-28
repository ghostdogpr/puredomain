package fixtures

import puredomain.Model
import puredomain.runtime.Formats

type FormatsOf[M] = M match { case Model[g, w] => Formats[g, w] }

given FormatsOf[Loyalty.type]   = Formats.derived
given FormatsOf[Cinema.type]    = Formats.derived
given FormatsOf[Bank.type]      = Formats.derived
given FormatsOf[Alarms.type]    = Formats.derived
given FormatsOf[Library.type]   = Formats.derived
given FormatsOf[Refunding.type] = Formats.derived
given FormatsOf[Reminders.type] = Formats.derived
given FormatsOf[Jobs.type]      = Formats.derived
given FormatsOf[Helpdesk.type]  = Formats.derived
given FormatsOf[Wallet.type]    = Formats.derived
given FormatsOf[Wiki.type]      = Formats.derived

given FormatsOf[Banking.type]    = Formats.derived
given FormatsOf[PayingOnce.type] = Formats.derived
