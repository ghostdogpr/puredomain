package puredomain.runtime

import scala.annotation.publicInBinary
import scala.compiletime.summonFrom
import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString, JsonValueCodec, ReaderConfig}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import puredomain.Duration
import puredomain.runtime.internal.Codecs

/**
  * Encodes and decodes stored values. The runtime derives a codec with jsoniter-scala unless you supply a
  * `JsonValueCodec[A]` at runtime creation. Conversion errors throw [[CodecFailure]].
  *
  * The store compares aggregate ids and view keys by their JSON text. Keep their encoding stable across releases and
  * ensure equal values encode identically. Sets, maps and decimal or floating-point numbers may need custom codecs.
  *
  * Derived codecs can lose nested options wrapped in value classes or opaque types. Empty opaque collections or
  * options can also decode as the field default. Use a custom codec if these distinctions matter.
  */
final class Json[A] @publicInBinary private[runtime] (codec: JsonValueCodec[A]) {
  def encode(value: A): String = convert(writeToString(value)(using codec))
  def decode(text: String): A  = convert(readFromString(text, Json.Reader)(using codec))

  private def convert[B](conversion: => B): B =
    try conversion
    catch {
      case NonFatal(error)           => throw CodecFailure(error)
      // Deeply nested values can overflow the stack during conversion.
      case error: StackOverflowError => throw CodecFailure(error)
    }
}

object Json {

  // The runtime stores the JSON of a model as texts in its own records, and these can be longer than the default limit.
  private val Reader = ReaderConfig.withMaxCharBufSize(Int.MaxValue - 2)

  inline given derived: [A] => Json[A] = {
    // Resolve overrides outside the scope of the local givens to avoid selecting those givens recursively.
    lazy val unit       = Codecs.find(Codecs.unit)
    lazy val duration   = Codecs.find(Codecs.duration)
    lazy val bigDecimal = Codecs.find(Codecs.bigDecimal)
    new Json({
      given JsonValueCodec[Unit]       = unit
      given JsonValueCodec[Duration]   = duration
      given JsonValueCodec[BigDecimal] = bigDecimal
      summonFrom {
        case codec: JsonValueCodec[A] => codec
        // Writing defaults and empty values preserves stored data when defaults change. Encoding every case as an
        // object lets it gain fields later. Maps need pairs because keys can have any type.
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
