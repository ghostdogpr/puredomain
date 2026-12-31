package puredomain.runtime.internal

import puredomain.runtime.Store.Schedule

// When a row is due and until when it is held, in milliseconds.
final private[puredomain] case class Times(due: Long, held: Long) {
  def ready: Long = due.max(held)
}

private[puredomain] object Times {
  val Never: Times = Times(Long.MaxValue, Long.MinValue)

  def after(current: Times, change: Schedule, now: Long): Times = change match {
    case Schedule.Wake(delay)      => current.copy(due = current.due.min(now + delay.toMillis))
    case Schedule.Set(Some(delay)) =>
      val end = now + delay.toMillis
      // Reset the hold to now so a repeatedly overdue row goes behind other ready rows.
      Times(if (current.due == Never.due) end else current.due.max(end), held = now)
    case Schedule.Set(None)        => Never
    case Schedule.Hold(delay)      => current.copy(held = now + delay.toMillis)
  }
}
