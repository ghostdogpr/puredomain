package puredomain.runtime.internal

import java.util.HexFormat
import java.util.concurrent.atomic.AtomicInteger

import scala.reflect.NameTransformer
import scala.util.Random

import puredomain.{Model, View}
import puredomain.internal.StoredMember
import puredomain.runtime.Json
import puredomain.runtime.Store.Key

// Group names determine lock order in Postgres. Checked rows come first to allow a single round trip. Values must
// precede their page entries to avoid deadlocks with concurrent removals.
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

  // A leading # distinguishes a hash from JSON. The row still contains the full id.
  private def short(json: String, most: Int): String = if (json.length <= most) json else s"#${Hash(json)}"
  def of(group: String, id: String): Key             = Key(group, short(id, Most))
  def isHash(key: Key): Boolean                      = key.id.startsWith("#")

  // Only the last part can be long.
  private def group(parts: String*): String = {
    val text = join(parts*)
    if (text.length <= Most) text else join(parts.init :+ s"#${Hash(parts.last)}"*)
  }

  // The states, or the heads of the histories, whose texts are the ids.
  def contents(aggregate: String): String                 = group("aggregate", aggregate)
  def history(aggregate: String, id: String): String      = group("history", aggregate, id)
  // The ids of the instances that have a state, in the order of their first saves.
  def instances(aggregate: String): String                = group("instance", aggregate)
  def index(aggregate: String, name: String, key: String) = group("index", aggregate, name, key)
  def snapshots(aggregate: String): String                = group("snapshot", aggregate)
  // Updating the guard makes a write conflict with deletion even when the state stays unchanged.
  def guards(aggregate: String): String                   = group("guard", aggregate)
  def delays(aggregate: String): String                   = group("late", aggregate)
  def additions(aggregate: String): Key                   = Key(group("addition"), join(aggregate))
  def deliveries(task: List[String]): String              = group("delivery" :: task*)
  def tasks(task: List[String]): String                   = group("task" :: task*)
  def work(task: List[String], id: String): String        = group("work" :: task ::: List(id)*)
  def values(view: String): String                        = group("value", view)
  def pages(view: String, first: Option[String]): String  = group("view page" :: view :: first.toList*)
  def letters(policy: String): String                     = group("dead letter", policy)

  val Outcomes: String                                = group("command")
  def outcomesOf(job: String): String                 = group("work command", job)
  def ownerOf(name: String, id: String): String       = join(name, short(id, Most / 5)).init + ","
  def outcome(owner: String, command: String): String = owner + short(join(command).tail, Most / 5)

  // The replay suffix sorts a replay after the current version and before the next delivery.
  def entry(version: Long, replay: Long = 0L): String = hex.toHexDigits(version) + hex.toHexDigits(replay)
  def versionIn(entry: String): Long                  = HexFormat.fromHexDigitsToLong(entry, 0, 16)

  def next(time: Long): String = hex.toHexDigits(time) + hex.toHexDigits(count.incrementAndGet()) + hex.toHexDigits(Random.nextInt())

  def part(delivery: String, index: Int): String = delivery + hex.toHexDigits(index)
  def isFirst(part: String): Boolean             = HexFormat.fromHexDigits(part, 32, 40) == 0

  def nameOf(part: StoredMember): String = part.storageName match {
    case name: String => name
    // The compiler adds a numeric suffix to local objects.
    case None         => NameTransformer.decode(part.getClass.getSimpleName.replaceFirst("(\\$\\d+)?\\$$", ""))
  }

  def problems(members: List[StoredMember]): List[String] =
    members.groupBy(nameOf).toList.flatMap { (name, same) =>
      def objects = same.map(member => Model.nameOf(member.getClass)).mkString(", ")
      if (name.isBlank) List(s"$objects has a blank storageName.")
      else if (same.sizeIs > 1) List(s"Storage name $name is shared by $objects. Give each a distinct storageName.")
      else Nil
    }

  def versionOf(view: View[?, ?]): String = s"${nameOf(view)}/${view.version}"
}
