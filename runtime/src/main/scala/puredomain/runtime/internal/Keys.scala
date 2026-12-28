package puredomain.runtime.internal

import java.util.HexFormat
import java.util.concurrent.atomic.AtomicInteger

import scala.reflect.NameTransformer
import scala.util.Random

import puredomain.View
import puredomain.runtime.Json
import puredomain.runtime.Store.Key

// The keys of all that a runtime stores. A group is a JSON array of what it is about, and an id is the JSON text of the
// id of an instance or of the key of a view, so both stay readable.
//
// A store such as Postgres locks rows in the order of their groups, and saves a round trip if the rows whose versions it
// checks come before the others, and if only the last of them can be new. So the words that start the groups sort in the
// order in which the runtime needs them: "aggregate", "command", "delivery", "task", "value", "view page", "work command",
// then "work". The rows that a write removes come last, so two folds of a value could deadlock if its pages came before it.
private[puredomain] object Keys {
  private val Most = 500

  private val hex                       = HexFormat.of()
  private val names: Json[List[String]] = Json.derived
  private val count                     = new AtomicInteger

  // Non-ASCII characters are only in the strings of a JSON text, which can have such escapes.
  def ascii(json: String): String =
    if (json.forall(isPrintable)) json else json.flatMap(c => if (isPrintable(c)) c.toString else s"\\u${hex.toHexDigits(c)}")

  private def isPrintable(c: Char): Boolean = c >= ' ' && c <= '~'

  // As a JSON array, so that the parts `a` and `b` can't be confused with the part `a,b`.
  def join(parts: String*): String = ascii(names.encode(parts.toList))

  // A hash replaces a JSON text that is too long, and no JSON text looks like it. The texts of the rows have the whole id.
  private def short(json: String, most: Int): String = if (json.length <= most) json else s"#${Hash(json)}"
  def of(group: String, id: String): Key             = Key(group, short(id, Most))
  def isHash(key: Key): Boolean                      = key.id.startsWith("#")

  // Only the last part can be long.
  private def group(parts: String*): String = {
    val text = join(parts*)
    if (text.length <= Most) text else join(parts.init :+ s"#${Hash(parts.last)}"*)
  }

  // The states, or the heads of the histories, whose texts are the ids.
  def contents(aggregate: String): String                = group("aggregate", aggregate)
  def history(aggregate: String, id: String): String     = group("history", aggregate, id)
  // The ids of the instances that have a state, in the order of their first saves.
  def instances(aggregate: String): String               = group("instance", aggregate)
  def snapshots(aggregate: String): String               = group("snapshot", aggregate)
  // A write that keeps something for an instance without changing it puts its guard, so that a deletion conflicts.
  def guards(aggregate: String): String                  = group("guard", aggregate)
  // How late the scheduled commands that failed are.
  def delays(aggregate: String): String                  = group("late", aggregate)
  def additions(aggregate: String): Key                  = Key(group("addition"), join(aggregate))
  def deliveries(task: List[String]): String             = group("delivery" :: task*)
  def tasks(task: List[String]): String                  = group("task" :: task*)
  def work(task: List[String], id: String): String       = group("work" :: task ::: List(id)*)
  def values(view: String): String                       = group("value", view)
  def pages(view: String, first: Option[String]): String = group("view page" :: view :: first.toList*)
  def letters(policy: String): String                    = group("dead letter", policy)

  // The outcomes of the commands that the application sends, and those of the commands that a policy sends for a job.
  val Outcomes: String                                = group("command")
  def outcomesOf(job: String): String                 = group("work command", job)
  // How the ids of the outcomes of an instance start.
  def ownerOf(name: String, id: String): String       = join(name, short(id, Most / 5)).init + ","
  def outcome(owner: String, command: String): String = owner + short(join(command).tail, Most / 5)

  // The id of an entry of a history, or of what is delivered to a task. A dead letter that is replayed comes after the
  // entries of `version` and before those of the next one, since these have a `replay` of 0.
  def entry(version: Long, replay: Long = 0L): String = hex.toHexDigits(version) + hex.toHexDigits(replay)
  def versionIn(entry: String): Long                  = HexFormat.fromHexDigitsToLong(entry, 0, 16)

  // One that is unique, and that comes after those that this runtime asked for before.
  def next(time: Long): String = hex.toHexDigits(time) + hex.toHexDigits(count.incrementAndGet()) + hex.toHexDigits(Random.nextInt())

  // The entries of one delivery. Exactly one of them `isFirst`.
  def part(delivery: String, index: Int): String = delivery + hex.toHexDigits(index)
  def isFirst(part: String): Boolean             = HexFormat.fromHexDigits(part, 32, 40) == 0

  // The name of an aggregate or a view, as the model gives it. An object that is declared in a method has a number after
  // its name.
  def nameOf(part: AnyRef): String = NameTransformer.decode(part.getClass.getSimpleName.replaceFirst("(\\$\\d+)?\\$$", ""))

  def versionOf(view: View[?, ?]): String = s"${nameOf(view)}/${view.version}"
}
