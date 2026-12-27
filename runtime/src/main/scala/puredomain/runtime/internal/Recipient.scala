package puredomain.runtime.internal

import scala.annotation.tailrec
import scala.collection.immutable.SeqMap
import scala.util.{Failure, Success, Try}

import puredomain.{Decider, Request}
import puredomain.internal.Handler
import puredomain.runtime.{Formats, IdReuse, Json, Store, StoreFailure}
import puredomain.runtime.Store.*
import puredomain.runtime.internal.Records.Receipt

// An aggregate or a transaction of the model, which decides the requests that are sent to it, and saves what they
// change.
abstract private[puredomain] class Recipient(store: Store, queues: Queues) extends caps.Pure {
  import Recipient.*

  val aggregate: Handler
  protected val formats: Formats.Recipient[aggregate.Context, aggregate.Id, aggregate.AnyCommand]

  final type Sent[E, A] = Request[?, E, A] { val aggregate: Recipient.this.aggregate.type }

  final def name: String = formats.name

  // How a message shows an id. It is empty for a transaction, which has none.
  def show(id: aggregate.Id): String

  // Here and below, `id` is the id of a request as JSON.
  protected def keysOf(id: String): Set[Key]

  // Reads the latest states if `last` is None.
  protected def decide[E, A](id: String, request: Sent[E, A], context: aggregate.Context, last: Option[Members]): Attempt[E, A]

  final def send[E, A](request: Sent[E, A], context: aggregate.Context, as: Option[CommandId[E]]): Either[E, A] = {
    val id = formats.id.encode(request.id)
    new Sending(id, request, context, as).settle(keysOf(id))
  }

  final def receiptOf(id: aggregate.Id, as: CommandId[?]): Key = receipt(formats.id.encode(id), as)

  private def receipt(id: String, as: CommandId[?]): Key =
    Key(as.sender.fold(Records.receipts)(_.receipts), Records.name(name, id, as.text))

  // Sends one request, and keeps a receipt if it has an id.
  final protected class Sending[E, A](id: String, request: Sent[E, A], context: aggregate.Context, as: Option[CommandId[E]]) {
    import request.command

    // Decides and saves with the turns of the instances `held`. If the request uses others and conflicts with another
    // write, it starts again with their turns too. Without any turn, it only saves what changes no instance.
    @tailrec def settle(held: Set[Key], last: Option[Members] = Some(Nil)): Either[E, A] =
      queues.run(held)(settleWith(held, last)) match {
        case Right(outcome) => outcome
        // After a conflict, it needs the latest states, since it can use a new instance each time.
        case Left(used)     => settle(held ++ used.map(_.key), Option.when(held.isEmpty)(used))
      }

    // Decides again after each conflict. It keeps its turns meanwhile, since other commands could otherwise make it wait
    // each time. Returns the instances that it used if some of them have no turn.
    @tailrec private def settleWith(held: Set[Key], last: Option[Members]): Either[Members, Either[E, A]] = {
      val attempt = decide(id, request, context, last)
      if (held.isEmpty && attempt.changesSomething) Left(attempt.members)
      else
        save(attempt) match {
          case Some(outcome) => Right(outcome)
          case None          =>
            checkSender()
            if (attempt.members.forall(member => held(member.key))) settleWith(held, last = None) else Left(attempt.members)
        }
    }

    // `others` replace the changes of the instances for the same keys. Returns None if the request must be decided again,
    // since another runtime has changed an instance.
    def save(attempt: Attempt[E, A], others: Map[Key, Change] = Map.empty): Option[Either[E, A]] =
      Decider.attempt(changesOf(attempt, others)) match {
        case Success(changes) if changes.nonEmpty =>
          Try(store.write(changes)) match {
            case Success(true)  =>
              if (attempt.outcome.isRight) attempt.members.foreach(_.keep())
              Some(attempt.outcome)
            case Success(false) => readReceipt().map(firstOutcome(_, _))
            // The write may have been done all the same, or an earlier send may have saved an outcome.
            case Failure(error) => Some(firstOutcomeOrFail(error))
          }
        // There is nothing to write, so no conflict tells that a state is old.
        case Success(_)                           => Option.when(isCurrent(attempt.members))(attempt.outcome)
        case Failure(error: InterruptedException) => throw error
        // A failure on an old state may not happen on the latest one.
        case Failure(error)                       =>
          Try(Option.when(isCurrent(attempt.members))(error)).fold(Some(_), identity).map(firstOutcomeOrFail)
      }

    private def changesOf(attempt: Attempt[E, A], others: Map[Key, Change]): Map[Key, Change] =
      if (attempt.changesNothing && as.isEmpty && others.isEmpty) Map.empty
      else
        SeqMap.from(
          attempt.changes ++
            as.map(as => receipt(id, as) -> Change(expect = Some(0L), put = Some(encodeReceipt(attempt.outcome)), isTemporary = as.sender.isEmpty)) ++
            sender.map(claim => claim.key -> Change(expect = Some(claim.value.version))) ++
            others
        )

    // The states of two instances can have been read at different times.
    private def isCurrent(members: Members): Boolean =
      (members.sizeIs <= 1 && members.forall(_.isRead)) || {
        val latest = store.get(members.map(_.key).toSet)
        members.forall(member => latest.get(member.key).fold(0L)(_.version) == member.version)
      }

    private def sender: Option[Claim] = as.flatMap(_.sender).map(_.claim)

    private def checkSender(): Unit = sender.foreach { claim =>
      if (!store.get(Set(claim.key)).get(claim.key).exists(_.version == claim.value.version))
        throw StoreFailure(new IllegalStateException("Another runtime has taken the task that sends this command."))
    }

    private def encodeReceipt(outcome: Either[E, A]): String = {
      val (rejection, value) = formats.outcomes(command).encode(outcome)
      Records.receipt.encode(Receipt(formats.command.encode(command), formats.context.encode(context), rejection, value))
    }

    private def readReceipt(): Option[(CommandId[E], String)] = as.flatMap { as =>
      val key = receipt(id, as)
      store.get(Set(key)).get(key).flatMap(_.text).map((as, _))
    }

    // Sending a request again can fail because the states have changed since. The outcome of the first send is then in
    // the receipt. Otherwise it throws `error`, even if reading the receipt fails too.
    private def firstOutcomeOrFail(error: Throwable): Either[E, A] =
      Try(readReceipt()).toOption.flatten.fold(throw error)(firstOutcome(_, _))

    // The outcome in the receipt, or a rejection if the receipt is the one of another command.
    private def firstOutcome(as: CommandId[E], first: String): Either[E, A] = {
      val kept   = Records.receipt.decode(first)
      val isSame = isText(kept.command, formats.command, command) && isText(kept.context, formats.context, context)
      // The receipt is that of the same command, so its outcome has the types of this one.
      if (isSame) formats.outcomes(command).decode(kept.rejection, kept.outcome).asInstanceOf[Either[E, A]]
      else Left(as.reject(IdReuse(name, show(request.id), as.text)))
    }

    // Compares the texts too, since a codec can read a value back as a different one.
    private def isText[B](text: String, format: Json[B], value: B): Boolean =
      Try(format.encode(value)).toOption.contains(text) || format.decode(text) == value
  }
}

private[runtime] object Recipient {
  type Members = List[Instances[?]#Member]

  // The outcome of one decision, and the instances that it used, in order.
  final class Attempt[+E, +A](val members: Members, result: Try[Either[E, A]]) {
    def outcome: Either[E, A] = result.get

    def changesNothing: Boolean = outcome.isLeft || members.forall(_.changesNothing)

    def changesSomething: Boolean = result.isSuccess && !changesNothing

    // They at least check that the instances haven't changed since.
    def changes: List[(Key, Change)] = if (outcome.isRight) members.flatMap(_.changes) else members.map(_.check)
  }
}
