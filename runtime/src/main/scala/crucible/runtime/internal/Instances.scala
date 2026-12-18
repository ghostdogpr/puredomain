package crucible.runtime.internal

import java.util.UUID

import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

import crucible.{Model, Request}
import crucible.runtime.{Formats, IdReuse, Store}
import crucible.runtime.Formats.convert
import crucible.runtime.Store.*
import crucible.runtime.internal.Cache.Snapshot

/**
  * Decides the commands and answers the queries of the instances of `aggregate`, on the states that it caches or loads.
  * Their events go to the queues of `views` and `policies`.
  */
final private[runtime] class Instances[C, V, D <: Model.Member[C]](val aggregate: D)(
  store: Store { type Stored = V },
  contexts: Format[C, V],
  formats: Formats.Aggregate[C, V, aggregate.Id, aggregate.State, aggregate.Event, aggregate.AnyCommand],
  views: List[ViewValues[V, ?, ?]],
  policies: List[String]
) {
  private type Current = Snapshot[aggregate.State]

  private val none = aggregate.readsNone

  private val cache = new Cache[Partition[V], aggregate.State]

  // The history of an event-sourced instance is kept, and the state of any other one.
  private val content: Key[V] = Key(List(if (aggregate.keepsHistory) "history" else "state"))

  private def name: String = formats.name

  // Sends the commands that the instances schedule.
  private val scheduled: Work[V] = new Work[V](s"scheduled/$name", apart = false)(id => s"A command scheduled by $name $id")(fire)

  // Each folds the events of a view. Its queue is named after both, so that a runtime whose version of the view doesn't read
  // this aggregate leaves its events to the others.
  private val folds: List[Work[V]] = views.map(foldWork(_))

  private def foldWork[K, A](view: ViewValues[V, K, A]): Work[V] =
    new Work[V](s"events/${view.name}/$name", apart = false)(id => s"Folding the events of $name $id into ${view.name}")(fold(view))

  /**
    * The background work of these instances.
    */
  def work: List[Work[V]] = scheduled :: folds

  /**
    * Decides `command` with `decide`, again as long as its instance changed before its outcome was saved.
    */
  def send[E, A](id: aggregate.Id, command: aggregate.AnyCommand, context: C | Unit, as: Option[String])(
    decide: aggregate.Decide[E, A]
  ): Either[E, A] =
    new Sending[E, A](instanceOf(id), id, command, aggregateContext(context), as.fold(Origin.Send)(Origin.SendWithId(_)))(decide).settle()

  /**
    * Sends the first scheduled command of `taken`, unless another runtime did. When its instance changes meanwhile, the
    * command is released.
    */
  private def fire(taken: Claim[V]): Unit = {
    val (id, command, context) = convert(taken.entries.headOption.map(store.records.decode) match {
      case Some(Record(_, command :: context)) => (formats.id.decode(taken.partition.id), formats.command.decode(command), decodeContext(context))
      case other                               => throw new IllegalArgumentException(s"$other isn't a scheduled command.")
    })
    val sending                = new Sending[Any, Any](taken.partition, id, command, context, Origin.Deadline(taken))(aggregate.request(id, command).decide)
    if (sending.attemptOnStored().isEmpty) Work.release(store, taken)
  }

  /**
    * Sends the command of `request` for a policy, once with the id `as`.
    */
  def sendFor[E, A](request: Request[?, E, A], context: Any, as: String): Either[E, A] = {
    val own = request.asInstanceOf[Request[aggregate.type, E, A]]
    send(own.id, own.command, context.asInstanceOf[C | Unit], Some(as))(own.decide)
  }

  private def aggregateContext(context: C | Unit): aggregate.Context = (if (none) () else context).asInstanceOf[aggregate.Context]

  private def encodeContext(context: aggregate.Context): List[V] = if (none) Nil else List(contexts.encode(context.asInstanceOf[C]))

  private def decodeContext(kept: List[V]): aggregate.Context = (kept match {
    case Nil           => ()
    case List(context) => contexts.decode(context)
    case other         => throw new IllegalArgumentException(s"$other isn't a context.")
  }).asInstanceOf[aggregate.Context]

  def answer[E, A](id: aggregate.Id, context: C)(read: aggregate.Read[E, A]): Either[E, A] =
    aggregate.answer(readLatest(instanceOf(id)).state, aggregateContext(context), id)(read)

  /**
    * Folds the events of `taken` into `values`. The first case of the view that matches an event folds it.
    */
  private def fold[K, A](values: ViewValues[V, K, A])(taken: Claim[V]): Unit = {
    val (id, events) = convert((formats.id.decode(taken.partition.id), taken.entries.flatMap(readEvents)))
    val folds        = values.view.on.all.filter(_.aggregate eq aggregate)
    val changes      = events.flatMap { (version, event) =>
      // The events are those of the aggregate that the fold names, but the compiler can't tell.
      val matches = folds.iterator.flatMap(from => from.changes((id, event).asInstanceOf[(from.aggregate.Id, from.aggregate.Event)]))
      matches.take(1).flatMap(_.map((key, change) => (version = version, key = key, change = change)))
    }
    if (values.fold(taken.partition, changes)) Work.finish(store, Finish.Remove(taken, taken.entries.size))
    else Work.release(store, taken)
  }

  private def eventsEntry(version: Long, events: Vector[V]): V = store.records.encode(Record(List(version.toString), events.toList))

  private def readEvents(entry: V): List[(Long, aggregate.Event)] = store.records.decode(entry) match {
    case Record(List(version), events) => events.map(event => (version.toLong, formats.event.decode(event)))
    case other                         => throw new IllegalArgumentException(s"$other isn't the events of a command.")
  }

  private def instanceOf(id: aggregate.Id): Partition[V] = convert(Partition(s"aggregate/$name", formats.id.encode(id)))

  /**
    * The stored state of `instance`, which is only decoded if it isn't the cached one.
    */
  private def readLatest(instance: Partition[V]): Current = {
    val known   = cache.get(instance).getOrElse(Snapshot(0L, aggregate.initial))
    val current =
      if (aggregate.keepsHistory) {
        val history = store.read(instance, content, known.version)
        val events  = convert(history.map(formats.event.decode))
        Snapshot(known.version + events.size, aggregate.replay(known.state, events))
      } else {
        val kept = store.get(instance, Set(content))
        convert(kept.get(content).fold(known)(v => if (v.version == known.version) known else Snapshot(v.version, formats.state.decode(v.value))))
      }
    cache.put(instance, current)
  }

  /**
    * Where a command comes from: a send without an id, a send with the id `as` that keeps its receipt, or a deadline, the
    * first entry of `taken`, which its decision finishes.
    */
  private enum Origin(val as: Option[String], val finish: Option[Finish[V]]) {
    case Send                      extends Origin(None, None)
    case SendWithId(id: String)    extends Origin(Some(id), None)
    case Deadline(taken: Claim[V]) extends Origin(None, Some(Finish.Remove(taken, 1)))
  }

  /**
    * A command sent to `instance` from `origin`.
    */
  final private class Sending[E, A](
    instance: Partition[V],
    id: aggregate.Id,
    command: aggregate.AnyCommand,
    context: aggregate.Context,
    origin: Origin
  )(decide: aggregate.Decide[E, A]) {

    def settle(): Either[E, A] = cache.get(instance).flatMap(attempt(_, fresh = false)).getOrElse(settleOnStored())

    @tailrec private def settleOnStored(): Either[E, A] = attemptOnStored() match {
      case Some(outcome) => outcome
      case None          => settleOnStored()
    }

    def attemptOnStored(): Option[Either[E, A]] = Try(readLatest(instance)) match {
      case Success(current) => attempt(current, fresh = true)
      case Failure(error)   => Some(firstOutcomeOrFail(error))
    }

    /**
      * Decides the command on `current` and saves what it changes, or returns `None` if `current` isn't the stored state.
      */
    private def attempt(current: Current, fresh: Boolean): Option[Either[E, A]] = Try(decideOn(current)) match {
      case Success((outcome, Some((after, batch)))) =>
        Try(store.write(instance, batch)) match {
          case Success(true)  =>
            cache.put(instance, after): Unit
            Some(outcome)
          case Success(false) => readReceipt().map(firstOutcome(_, _))
          // The write may have been done even so, or done before.
          case Failure(error) => Some(firstOutcomeOrFail(error))
        }
      // Nothing is saved, so a decision on a cached state is checked here.
      case Success((outcome, None))                 =>
        if (fresh) Some(outcome) else Option.when(readLatest(instance).version == current.version)(outcome)
      // What fails on a cached state may not fail on the stored one.
      case Failure(error)                           => if (fresh) Some(firstOutcomeOrFail(error)) else None
    }

    /**
      * The outcome of the command on `current`, with what it leaves and what to write, if anything.
      */
    private def decideOn(current: Current): (Either[E, A], Option[(Current, Batch[V])]) = {
      val decision = aggregate.run(current.state, context, id)(decide)
      val outcome  = decision.map(_.reply)
      val after    = decision.fold(_ => current.state, _.after)
      val events   = decision.fold(_ => Vector.empty, _.events)
      val planned  = decision.fold(_ => Vector.empty, _.deadlines)
      // By reference, since equal states can still differ, such as maps in another order.
      val changed  = events.nonEmpty || (after.asInstanceOf[AnyRef] ne current.state.asInstanceOf[AnyRef])
      convert {
        lazy val from = encodeContext(context)
        val write     = Option.when(changed || planned.nonEmpty || origin != Origin.Send) {
          val encodedEvents = events.map(formats.event.encode)
          val commands      = planned.map { d =>
            Entries(
              scheduled.queue,
              Vector(store.records.encode(Record(Nil, formats.command.encode(d.command) :: from))),
              d.after.millis.millis
            )
          }
          val receipts      = origin.as.map(as => receipt(as) -> encodeReceipt(outcome, from)).toMap
          // The version counts the events of an event-sourced instance, and the writes of the state of any other one.
          val version       = current.version + (if (aggregate.keepsHistory) events.size else if (changed) 1 else 0)
          val state         = Option.when(changed && !aggregate.keepsHistory)(content -> formats.state.encode(after))
          val history       = Option.when(changed && aggregate.keepsHistory)(content -> encodedEvents)
          val deliveries    =
            if (events.isEmpty) Nil
            else
              folds.map(work => Entries(work.queue, Vector(eventsEntry(version, encodedEvents)))) ++
                policies.map(queue => Entries(queue, encodedEvents.map(Jobs.jobEntry(store, UUID.randomUUID().toString, 0, _))))
          val batch         = Batch(
            expect = receipts.map((key, _) => key -> 0L) + (content -> current.version),
            put = receipts ++ state,
            append = history.toMap,
            add = commands ++ deliveries,
            finish = origin.finish
          )
          (Snapshot(version, after), batch)
        }
        (outcome, write)
      }
    }

    private def receipt(as: String): Key[V] = Key(List("receipt", as))

    private def encodeReceipt(outcome: Either[E, A], from: List[V]): V = {
      val (rejection, value) = formats.outcomes(command).encode(outcome)
      store.records.encode(Record(rejection.toList, (formats.command.encode(command) :: from) :+ value))
    }

    private def readReceipt(): Option[(String, V)] = origin.as.flatMap { as =>
      val key = receipt(as)
      store.get(instance, Set(key)).get(key).map(kept => (as, kept.value))
    }

    /**
      * The first outcome of a command that fails now, if it was sent before with the same id, when the state was another one.
      * Otherwise it fails with `error`, even if the receipt can't be read.
      */
    private def firstOutcomeOrFail(error: Throwable): Either[E, A] =
      Try(readReceipt()).toOption.flatten.fold(throw error)(firstOutcome(_, _))

    /**
      * The outcome in the receipt `first`, which has the id `as` of this command, if it is that of the same one.
      */
    private def firstOutcome(as: String, first: V): Either[E, A] = {
      val (sent, from, rejection, outcome) = convert(store.records.decode(first) match {
        case Record(names, sent :: (from :+ outcome)) => (formats.command.decode(sent), decodeContext(from), names.headOption, outcome)
        case other                                    => throw new IllegalArgumentException(s"$other isn't a receipt.")
      })
      // The outcome has the types of this command's, since it is the outcome of the same one.
      if (sent == command && from == context) convert(formats.outcomes(command).decode(rejection, outcome).asInstanceOf[Either[E, A]])
      else throw IdReuse(name, id.toString, as)
    }
  }
}
