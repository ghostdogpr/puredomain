package crucible.runtime

import scala.concurrent.duration.{Duration, FiniteDuration}

/**
  * Where runtimes keep their models, and how those that share a store coordinate. An application creates one, such as
  * `Store.inMemory()`, and gives it to its runtimes. What a store uses, such as a pool of connections, belongs to the
  * application, which closes it after its runtimes.
  *
  * A store knows nothing of models. It keeps three things, whose contents it never looks into:
  *   - values, each by its key,
  *   - streams of numbered entries, each by its key, to which entries are only appended,
  *   - queues, whose entries are taken for a while, in order, and then removed.
  *
  * Each operation blocks until it is done, and is atomic, as if they all ran one after the other, and sees everything that was
  * written before it. One that fails throws a [[StoreFailure]], which the runtime gives to its caller. A key is either that
  * of a value or that of a stream.
  */
trait Store {
  import Store.*

  /**
    * What the store keeps, such as a JSON text. Two ids or two keys of a view that are equal are encoded as values that are
    * equal with `==`, and the store must tell the others apart. What the store gives back, such as the id of what is taken,
    * is equal to what it was given.
    */
  type Stored

  /**
    * How the store encodes an `A`. `Runtime(Shop, store)` looks for the given of each type of the model, so that a type that
    * can't be stored is a compile error there.
    */
  type Format[A] <: Store.Format[A, Stored]

  /**
    * How the store encodes several values as one, such as a JSON object with two arrays. Runtimes use it for what they keep
    * besides the types of a model.
    */
  def records: Store.Format[Record[Stored], Stored]

  /**
    * The values of `keys`, without the keys that have none. They are found by the keys as they were given, and not as the
    * store rebuilds them from what it keeps, such as a JSON text that it spells in its own way.
    */
  def get(keys: Set[Key[Stored]]): Map[Key[Stored], Versioned[Stored]]

  /**
    * The entries of a stream that follow the first `after` ones, in order. `after` counts the entries of this stream, and
    * isn't a position that streams share. The version of a stream is the number of its entries, so a stream that nothing
    * was appended to has the version 0.
    */
  def read(stream: Key[Stored], after: Long): Vector[Stored]

  /**
    * Writes all of `batch` or nothing, after these checks, in this order:
    *   - `Exists`, with the value found, if the key to insert has one.
    *   - `Conflict` if a key doesn't have the version that is expected, or if what the batch finishes was finished or taken
    *     again since.
    *   - `Done` otherwise.
    *
    * A write that can't be done because of another one at the same time, such as one that a database stops to break a
    * deadlock, can return `Conflict` instead of failing, as long as it writes nothing, since the runtime treats it as any
    * other conflict.
    */
  def write(batch: Batch[Stored]): Result[Stored]

  /**
    * Takes the first entries of one id of one of `queues`, `limit` of those whose delay is over or all of them if there are
    * fewer, or returns `None`. It can return `None` for a while even when there are entries to take, such as while the store
    * hasn't been told of them yet, and a later call takes them. It can pick any of the ids that it can take, and skip one that
    * another operation is writing at the same time, such as a row that a database has locked, as long as each id is taken in
    * the end and none waits for ever.
    *
    * Nothing else of the same id in the same queue can be taken until these entries are finished, or for the time of `lease`.
    * After it, they can still be finished as long as they haven't been taken again.
    */
  def take(queues: List[String], lease: FiniteDuration, limit: Int): Option[Claim[Stored]]
}

object Store {

  /**
    * A store that keeps everything in memory, for tests and for trying a model. Runtimes that are given the same one share
    * their instances.
    */
  def inMemory(): InMemoryStore = new InMemoryStore

  /**
    * How a store encodes an `A` as a `V`. A value that can't be encoded or decoded throws.
    */
  trait Format[A, V] {
    def encode(value: A): V
    def decode(stored: V): A
  }

  /**
    * Several values that are kept as one, with the texts that the runtime keeps with them.
    */
  final case class Record[+V](names: List[String], values: List[V])

  /**
    * The key of a value or of a stream: an encoded id, among those that have the same `names`. A name can be any text, such
    * as the id that a caller gives a command.
    */
  final case class Key[+V](names: List[String], id: V)

  /**
    * A value with its version, which is the number of times it was written.
    */
  final case class Versioned[+V](version: Long, value: V)

  /**
    * What to write at once, to values, to streams and to queues.
    */
  final case class Batch[V](values: Values[V] = Values[V](), streams: Streams[V] = Streams[V](), queues: Queues[V] = Queues[V]())

  /**
    * What a batch writes to values.
    *   - `insert`: a value to write only if its key has none.
    *   - `expect`: the versions that values must have, 0 for one that must not exist.
    *   - `put`: the values to write, which each add 1 to the version of their key.
    */
  final case class Values[V](
    insert: Option[(key: Key[V], value: V)] = None,
    expect: Map[Key[V], Long] = Map.empty[Key[V], Long],
    put: Map[Key[V], V] = Map.empty[Key[V], V]
  )

  /**
    * What a batch writes to streams.
    *   - `expect`: the versions that streams must have, 0 for one that nothing was appended to.
    *   - `append`: the entries to add at the end of streams.
    */
  final case class Streams[V](expect: Map[Key[V], Long] = Map.empty[Key[V], Long], append: Map[Key[V], Vector[V]] = Map.empty[Key[V], Vector[V]])

  /**
    * What a batch writes to queues.
    *   - `add`: the entries to add to queues, after `finish` is applied.
    *   - `finish`: what was claimed from a queue, and what becomes of its entries.
    */
  final case class Queues[V](add: Vector[Entries[V]] = Vector.empty, finish: Option[Finish[V]] = None)

  /**
    * How a batch finishes `claim`, so that its line can be taken again.
    */
  enum Finish[+V] {

    /**
      * The first `done` entries of `claim` are removed, at most their number, and the others can be taken again at once,
      * so that removing none releases them.
      */
    case Remove(claim: Claim[V], done: Int)

    /**
      * The first entry of `claim` becomes `first`, in the same place in its line, so that the entries after it stay after
      * it, and the line can be taken again once the delay `after` is over.
      */
    case Replace(claim: Claim[V], first: V, after: FiniteDuration)

    def claim: Claim[V]
  }

  /**
    * `values` to add to the line of `id` in `queue`, which can be taken once the delay `after` is over, by the clock of the
    * store, and at once if it is negative. The entries of a line are taken in the order in which their delays end. Those
    * whose delays end together, and those without any, are taken in the order in which they were added, even if the clock
    * goes back. Entries that are added while others of their line are claimed, until those are finished or taken again, come
    * after them, so that finishing those never removes these.
    */
  final case class Entries[+V](queue: String, id: V, values: Vector[V], after: FiniteDuration = Duration.Zero)

  /**
    * The first `entries` of `id` in `queue`, taken for a while. `token` identifies this claim among all those of the store, so
    * taking the same entries again gives another one.
    */
  final case class Claim[+V](token: Long, queue: String, id: V, entries: Vector[V])

  enum Result[+V] {
    case Done, Conflict
    case Exists(value: V)
  }
}
