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
  * derived codecs don't do it for a type that contains a `Set`, a `Map` or a `BigDecimal`: `Set(1, 2)` and `Set(2, 1)` are equal,
  * and written as `[1,2]` and `[2,1]`. Give a codec for an id or a key that contains one, such as one that sorts the elements.
  *
  * A command that is sent again with its id is compared with the first one once it is decoded, so an array in it makes them
  * different.
  */
final class Json[A] @publicInBinary private[runtime] (codec: JsonValueCodec[A]) {
  def encode(value: A): String = convert(writeToString(value)(using codec))
  def decode(text: String): A  = convert(readFromString(text, Json.Reader)(using codec))

  private def convert[B](conversion: => B): B =
    try conversion
    catch { case NonFatal(error) => throw CodecFailure(error) }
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
    lazy val unit     = Codecs.find(Codecs.unit)
    lazy val duration = Codecs.find(Codecs.duration)
    new Json({
      given JsonValueCodec[Unit]     = unit
      given JsonValueCodec[Duration] = duration
      summonFrom {
        case codec: JsonValueCodec[A] => codec
        // It writes every field, and reads it as it is, so that a field doesn't get its default back after it was emptied, or
        // another value when its default changes. It accepts recursive types, and reads collections and integers of any size, since
        // it only reads what it wrote. It writes a map as an array of pairs, since the keys of a JSON object are texts, and those
        // of a map can be of any type.
        case _                        =>
          JsonCodecMaker.make[A](
            CodecMakerConfig
              .withTransientDefault(false)
              .withTransientEmpty(false)
              .withTransientNone(false)
              .withUseDefaultForNullOrEmpty(false)
              .withAllowRecursiveTypes(true)
              .withMapAsArray(true)
              .withMapMaxInsertNumber(Int.MaxValue)
              .withSetMaxInsertNumber(Int.MaxValue)
              .withBitSetValueLimit(Int.MaxValue)
              .withBigIntDigitsLimit(Int.MaxValue)
          )
      }
    })
  }
}
