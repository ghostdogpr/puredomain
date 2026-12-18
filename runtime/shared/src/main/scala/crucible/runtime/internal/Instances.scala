package crucible.runtime.internal

import java.util.UUID

import scala.concurrent.duration.*

import kyo.compat.*

import crucible.{Model, Request}
import crucible.runtime.{Formats, IdReuse, Store}
import crucible.runtime.Store.*
import crucible.runtime.internal.Cache.Snapshot
import crucible.runtime.internal.Operations.*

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

  private val cache = new Cache[Key[V], aggregate.State]

  private def name: String = formats.name

  // Sends the commands that the instances schedule.
  private val scheduled: Work[V] = new Work[V](s"scheduled/$name")(id => s"A command scheduled by $name $id")(fire)

  // Each folds the events of a view. Its queue is named after both, so that a runtime whose version of the view doesn't read
  // this aggregate leaves its events to the others.
  private val folds: List[Work[V]] = views.map(foldWork(_))

  private def foldWork[K, A](view: ViewValues[V, K, A]): Work[V] =
    new Work[V](s"events/${view.name}/$name")(id => s"Folding the events of $name $id into ${view.name}")(fold(view))

  /**
    * The background work of these instances.
    */
  def work: List[Work[V]] = scheduled :: folds

  /**
    * Decides `command` with `decide`, again as long as its instance changed before its outcome was saved.
    */
  def send[E, A](id: aggregate.Id, command: aggregate.AnyCommand, context: C | Unit, as: Option[String])(
    decide: aggregate.Decide[E, A]
  ): CIO[Either[E, A]] =
    instance(id).flatMap(new Sending[E, A](_, id, command, aggregateContext(context), as.fold(Origin.Send)(Origin.SendWithId(_)))(decide).settle)

  /**
    * Sends the first scheduled command of `taken`, unless another runtime did. When its instance changes meanwhile, the
    * command is released.
    */
  private def fire(taken: Claim[V]): CIO[Unit] =
    runCodec(taken.entries.headOption.map(store.records.decode) match {
      case Some(Record(_, command :: context)) => (formats.id.decode(taken.id), formats.command.decode(command), decodedContext(context))
      case other                               => throw new IllegalArgumentException(s"$other isn't a scheduled command.")
    }).flatMap { (id, command, context) =>
      new Sending[Any, Any](instance(taken.id), id, command, context, Origin.Deadline(taken))(aggregate.request(id, command).decide).attemptOnStored
        .flatMap(_.fold(release(store)(taken))(_ => CIO.unit))
    }

  /**
    * Sends the command of `request` for a policy, once with the id `as`.
    */
  def sendFor[E, A](request: Request[?, E, A], context: Any, as: String): CIO[Either[E, A]] = {
    val own = request.asInstanceOf[Request[aggregate.type, E, A]]
    send(own.id, own.command, context.asInstanceOf[C | Unit], Some(as))(own.decide)
  }

  private def aggregateContext(context: C | Unit): aggregate.Context = (if (none) () else context).asInstanceOf[aggregate.Context]

  private def encodedContext(context: aggregate.Context): List[V] = if (none) Nil else List(contexts.encode(context.asInstanceOf[C]))

  private def decodedContext(kept: List[V]): aggregate.Context = (kept match {
    case Nil           => ()
    case List(context) => contexts.decode(context)
    case other         => throw new IllegalArgumentException(s"$other isn't a context.")
  }).asInstanceOf[aggregate.Context]

  def answer[E, A](id: aggregate.Id, context: C)(read: aggregate.Read[E, A]): CIO[Either[E, A]] =
    instance(id).flatMap(readLatest).flatMap(current => CIO.defer(aggregate.answer(current.state, aggregateContext(context), id)(read)))

  /**
    * Folds the events of `taken` into `values`. The first case of the view that matches an event folds it.
    */
  private def fold[K, A](values: ViewValues[V, K, A])(taken: Claim[V]): CIO[Unit] =
    runCodec((formats.id.decode(taken.id), taken.entries.map(formats.event.decode))).flatMap { (id, events) =>
      CIO
        .defer {
          val folds = values.view.on.all.filter(_.aggregate eq aggregate)
          events.flatMap { event =>
            // The events are those of the aggregate that the fold names, but the compiler can't tell.
            folds.iterator.flatMap(from => from.changes((id, event).asInstanceOf[(from.aggregate.Id, from.aggregate.Event)])).take(1).flatten
          }
        }
        .flatMap(values.fold(taken, _))
    }

  // The history of an event-sourced instance is kept, and the state of any other one.
  private def instance(id: V): Key[V] = Key(List(if (aggregate.keepsHistory) "history" else "state", name), id)

  private def instance(id: aggregate.Id): CIO[Key[V]] = runCodec(instance(formats.id.encode(id)))

  /**
    * The stored state of `instance`, which is only decoded if it isn't the cached one.
    */
  private def readLatest(instance: Key[V]): CIO[Current] =
    CIO
      .defer(cache.get(instance).getOrElse(Snapshot(0L, aggregate.initial)))
      .flatMap { known =>
        if (aggregate.keepsHistory)
          useStore(store)(_.read(instance, known.version)).flatMap { history =>
            runCodec(history.map(formats.event.decode)).flatMap { events =>
              CIO.defer(Snapshot(known.version + events.size, aggregate.replay(known.state, events)))
            }
          }
        else
          useStore(store)(_.get(Set(instance))).flatMap { kept =>
            runCodec(
              kept.get(instance).fold(known)(v => if (v.version == known.version) known else Snapshot(v.version, formats.state.decode(v.value)))
            )
          }
      }
      .flatMap(current => CIO.defer(cache.put(instance, current)))

  /**
    * Where a command comes from: a send without an id, a send with the id `as` that keeps its receipt, or a deadline, the
    * first entry of `taken`, which its decision finishes.
    */
  private enum Origin {
    case Send
    case SendWithId(as: String)
    case Deadline(taken: Claim[V])
  }

  /**
    * A command sent to `instance` from `origin`.
    */
  final private class Sending[E, A](
    instance: Key[V],
    id: aggregate.Id,
    command: aggregate.AnyCommand,
    context: aggregate.Context,
    origin: Origin
  )(decide: aggregate.Decide[E, A]) {

    def settle: CIO[Either[E, A]] = cache.get(instance).fold(attemptOnStored)(attempt(_, fresh = false)).flatMap(orAgain)

    def attemptOnStored: CIO[Option[Either[E, A]]] = readLatest(instance).fold(attempt(_, fresh = true), firstOutcomeOrFail(_).map(Some(_)))

    private def orAgain(outcome: Option[Either[E, A]]): CIO[Either[E, A]] = outcome.fold(attemptOnStored.flatMap(orAgain))(CIO.value(_))

    /**
      * Decides the command on `current` and saves what it changes, or returns `None` if `current` isn't the stored state.
      */
    private def attempt(current: Current, fresh: Boolean): CIO[Option[Either[E, A]]] =
      decideOn(current).fold(
        {
          case (outcome, Some((after, batch))) =>
            useStore(store)(_.write(batch)).fold(
              (_, origin) match {
                case (Result.Done, _)                              => CIO.defer(cache.put(instance, after)).map(_ => Some(outcome))
                case (Result.Exists(first), Origin.SendWithId(as)) => firstOutcome(as, first).map(Some(_))
                // Only a command sent with an id has a receipt that can exist already.
                case _                                             => CIO.value(None)
              },
              // The write may have been done even so, or done before.
              firstOutcomeOrFail(_).map(Some(_))
            )
          // Nothing is saved, so a decision on a cached state is checked here.
          case (outcome, None)                 =>
            if (fresh) CIO.value(Some(outcome))
            else readLatest(instance).map(stored => Option.when(stored.version == current.version)(outcome))
        },
        // What fails on a cached state may not fail on the stored one.
        error => if (fresh) firstOutcomeOrFail(error).map(Some(_)) else CIO.value(None)
      )

    /**
      * The outcome of the command on `current`, with what it leaves and what to write, if anything.
      */
    private def decideOn(current: Current): CIO[(Either[E, A], Option[(Current, Batch[V])])] =
      CIO.defer(aggregate.run(current.state, context, id)(decide)).flatMap { decision =>
        val outcome = decision.map(_.reply)
        val after   = decision.fold(_ => current.state, _.after)
        val events  = decision.fold(_ => Vector.empty, _.events)
        val planned = decision.fold(_ => Vector.empty, _.deadlines)
        // By reference, since equal states can still differ, such as maps in another order.
        val changed = events.nonEmpty || (after.asInstanceOf[AnyRef] ne current.state.asInstanceOf[AnyRef])
        runCodec {
          lazy val from = encodedContext(context)
          val write     = Option.when(changed || planned.nonEmpty || origin != Origin.Send) {
            val encodedEvents     = events.map(formats.event.encode)
            val commands          = planned.map { d =>
              Entries(
                scheduled.queue,
                instance.id,
                Vector(store.records.encode(Record(Nil, formats.command.encode(d.command) :: from))),
                d.after.millis.millis
              )
            }
            val version           = Map(instance -> current.version)
            val receipts          = origin match {
              case Origin.SendWithId(as) => Some((key = receipt(as), value = encodedReceipt(outcome, from)))
              case _                     => None
            }
            // The version is that of the history of an event-sourced instance, and that of the state of any other one.
            val (values, streams) =
              if (aggregate.keepsHistory)
                (Values(insert = receipts), Streams(expect = version, append = if (changed) Map(instance -> encodedEvents) else Map.empty))
              else
                (
                  Values(insert = receipts, expect = version, put = if (changed) Map(instance -> formats.state.encode(after)) else Map.empty),
                  Streams[V]()
                )
            val jobs              = policies.filter(_ => events.nonEmpty).map { queue =>
              Entries(queue, instance.id, encodedEvents.map(Jobs.jobEntry(store, UUID.randomUUID().toString, 0, _)))
            }
            val batch             = Batch(
              values,
              streams,
              Queues(
                add = folds.filter(_ => events.nonEmpty).map(work => Entries(work.queue, instance.id, encodedEvents)).toVector ++ jobs ++ commands,
                finish = origin match {
                  case Origin.Deadline(taken) => Some(Finish.Remove(taken, 1))
                  case _                      => None
                }
              )
            )
            (Snapshot(current.version + batch.values.put.size + batch.streams.append.values.map(_.size).sum, after), batch)
          }
          (outcome, write)
        }
      }

    private def receipt(as: String): Key[V] = Key(List("receipt", name, as), instance.id)

    private def encodedReceipt(outcome: Either[E, A], from: List[V]): V = {
      val (rejection, value) = formats.outcomes(command).encode(outcome)
      store.records.encode(Record(rejection.toList, (formats.command.encode(command) :: from) :+ value))
    }

    /**
      * The first outcome of a command that fails now, if it was sent before with the same id, when the state was another one.
      * Otherwise it fails with `error`, even if the receipt can't be read.
      */
    private def firstOutcomeOrFail(error: Throwable): CIO[Either[E, A]] = origin match {
      case Origin.SendWithId(as) =>
        val key = receipt(as)
        useStore(store)(_.get(Set(key))).fold(_.get(key).fold(CIO.fail(error))(first => firstOutcome(as, first.value)), _ => CIO.fail(error))
      case _                     => CIO.fail(error)
    }

    /**
      * The outcome in the receipt `first`, which has the id `as` of this command, if it is that of the same one.
      */
    private def firstOutcome(as: String, first: V): CIO[Either[E, A]] =
      runCodec(store.records.decode(first) match {
        case Record(names, sent :: (from :+ outcome)) => (formats.command.decode(sent), decodedContext(from), names.headOption, outcome)
        case other                                    => throw new IllegalArgumentException(s"$other isn't a receipt.")
      }).flatMap { (sent, from, rejection, outcome) =>
        // The outcome has the types of this command's, since it is the outcome of the same one.
        if (sent == command && from == context) runCodec(formats.outcomes(command).decode(rejection, outcome).asInstanceOf[Either[E, A]])
        else CIO.fail(IdReuse(name, id.toString, as))
      }
  }
}
