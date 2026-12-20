package crucible.runtime

import scala.annotation.publicInBinary
import scala.compiletime.summonFrom
import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString, JsonValueCodec, ReaderConfig}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import crucible.Duration
import crucible.runtime.internal.Codecs

/**
  * How runtimes encode an `A` for their stores: as the JSON text that `codec` writes. A value that can't be encoded or decoded
  * throws a [[CodecFailure]].
  *
  * Two ids of an aggregate, or two keys of a view, that are equal must be encoded as equal texts, or they are kept apart. The
  * derived codecs don't do it for a type that contains a `Set`, a `Map`, a `BigDecimal`, a `Double` or a `Float`: `Set(1, 2)` and
  * `Set(2, 1)` are equal, and written as `[1,2]` and `[2,1]`. Give a codec for an id or a key that contains one, such as one that
  * sorts the elements. An id or a key whose type gets a new field in a newer version of the model, even an option, has another
  * text too, so what was kept under the old one isn't found any more.
  *
  * The derived codecs read two kinds of values back as others. `Some` of a value class or an opaque type that holds `None` is
  * read as `None`. A field whose type is an opaque type of a collection or of an option is read as its default when it is empty, so
  * don't give it a default that isn't empty.
  *
  * A command that is sent again with its id is compared with the first one once it is decoded, and so is its context, so an array
  * in one of them makes them different.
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

  // The values of a model are texts in the records of the runtime, and can be longer than the default limit of a text.
  private val Reader = ReaderConfig.withMaxCharBufSize(Int.MaxValue - 2)

  /**
    * The format of a type with the `JsonValueCodec` that is given where the runtime is created, or else with one that
    * jsoniter-scala derives.
    */
  inline given derived: [A] => Json[A] = {
    // Each is only evaluated if it is used. The givens are in their own block, so that these don't find them.
    lazy val unit       = Codecs.find(Codecs.unit)
    lazy val duration   = Codecs.find(Codecs.duration)
    lazy val bigDecimal = Codecs.find(Codecs.bigDecimal)
    new Json({
      given JsonValueCodec[Unit]       = unit
      given JsonValueCodec[Duration]   = duration
      given JsonValueCodec[BigDecimal] = bigDecimal
      summonFrom {
        case codec: JsonValueCodec[A] => codec
        // It writes every field, and reads it as it is, so that a field doesn't get its default back after it was emptied, or
        // another value when its default changes. It accepts recursive types, and reads collections and integers of any size, since
        // it only reads what it wrote. It writes a map as an array of pairs, since the keys of a JSON object are texts, and those
        // of a map can be of any type. It writes the name of a case around its value, so that a given codec of a case can be used,
        // and writes a case without fields in the same way, so that a newer version of the model can add its first field.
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
