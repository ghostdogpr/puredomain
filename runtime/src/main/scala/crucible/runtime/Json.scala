package crucible.runtime

import scala.annotation.publicInBinary
import scala.compiletime.summonFrom
import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString, JsonValueCodec, ReaderConfig}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import crucible.Duration
import crucible.runtime.internal.Codecs

/**
  * How runtimes encode an `A` for their store, as JSON text. The codec is derived with jsoniter-scala, unless a
  * `JsonValueCodec[A]` is given where the runtime is created. A value that can't be encoded or decoded throws a
  * [[CodecFailure]].
  *
  * Ids of an aggregate and keys of a view are compared by their texts, so equal ones must have the same text. The
  * derived codecs don't ensure it for a type that contains a `Set`, a `Map`, a `BigDecimal`, a `Double` or a `Float`.
  * For example, `Set(1, 2)` and `Set(2, 1)` are equal, but their texts are `[1,2]` and `[2,1]`. For such a type, give a
  * codec that always writes equal values in the same way. Adding a field to the type of an id or a key, even an
  * optional one, also changes its text, so what was stored under the old text isn't found any more.
  *
  * The derived codecs read two kinds of values back as different ones. `Some(None)` is read as `None` when the inner
  * option is in a value class or an opaque type. An empty collection or option whose type is opaque is read as the
  * default of its field, so don't give such a field a default that isn't empty.
  *
  * A command that is sent again with its id must be equal to the first one, and so must its context. Two arrays are
  * never equal, so don't use them there.
  */
final class Json[A] @publicInBinary private[runtime] (codec: JsonValueCodec[A]) {
  def encode(value: A): String = convert(writeToString(value)(using codec))
  def decode(text: String): A  = convert(readFromString(text, Json.Reader)(using codec))

  private def convert[B](conversion: => B): B =
    try conversion
    catch {
      case NonFatal(error)           => throw CodecFailure(error)
      // A value that is nested too deeply.
      case error: StackOverflowError => throw CodecFailure(error)
    }
}

object Json {

  // The runtime stores the JSON of a model as texts in its own records, and these can be longer than the default limit.
  private val Reader = ReaderConfig.withMaxCharBufSize(Int.MaxValue - 2)

  inline given derived: [A] => Json[A] = {
    // Lazy, since most types use none of them. They are found outside the block of the givens, so that they don't find
    // these givens.
    lazy val unit       = Codecs.find(Codecs.unit)
    lazy val duration   = Codecs.find(Codecs.duration)
    lazy val bigDecimal = Codecs.find(Codecs.bigDecimal)
    new Json({
      given JsonValueCodec[Unit]       = unit
      given JsonValueCodec[Duration]   = duration
      given JsonValueCodec[BigDecimal] = bigDecimal
      summonFrom {
        case codec: JsonValueCodec[A] => codec
        // Every field is written, and none is read as its default when it is empty, so that a stored value never changes
        // when a default does. A map is written as an array of pairs, since its keys can be of any type. Each case is
        // written as an object with its name, even without fields, so that it can have a codec of its own and get fields
        // later. Nothing limits the sizes, since it only reads what it wrote.
        case _                        =>
          JsonCodecMaker.make[A](
            CodecMakerConfig
              .withTransientDefault(false)
              .withTransientEmpty(false)
              .withTransientNone(false)
              .withUseDefaultForNullOrEmpty(false)
              .withAllowRecursiveTypes(true)
              .withMapAsArray(true)
              .withDiscriminatorFieldName(None)
              .withCirceLikeObjectEncoding(true)
              .withMapMaxInsertNumber(Int.MaxValue)
              .withSetMaxInsertNumber(Int.MaxValue)
              .withBitSetValueLimit(Int.MaxValue)
              .withBigIntDigitsLimit(Int.MaxValue)
          )
      }
    })
  }
}
