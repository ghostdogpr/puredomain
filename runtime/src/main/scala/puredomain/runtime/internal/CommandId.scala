package puredomain.runtime.internal

import puredomain.runtime.Store.Claim

final private[puredomain] case class CommandId(text: String, sender: Option[Sender] = None)

// The task of the policy that sends a command.
final private[puredomain] case class Sender(claim: Claim, receipts: String)
