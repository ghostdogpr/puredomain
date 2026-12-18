package crucible.runtime

import scala.annotation.publicInBinary

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString, JsonValueCodec}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import crucible.Duration
import crucible.runtime.internal.Codecs

/**
  * How a store that keeps JSON texts, such as the Postgres store, encodes an `A`: as the JSON text that `codec` writes.
  */
final class Json[A] @publicInBinary private[runtime] (codec: JsonValueCodec[A]) extends Store.Format[A, String] {
  def encode(value: A): String  = writeToString(value)(using codec)
  def decode(stored: String): A = readFromString(stored)(using codec)
}

object Json extends DerivedJson {

  /**
    * The format of a type whose `JsonValueCodec` is given where the runtime is created, which is used instead of a derived
    * one.
    */
  given codec: [A] => (codec: JsonValueCodec[A]) => Json[A] = new Json(codec)
}

private[runtime] trait DerivedJson {

  /**
    * The formats of the types that jsoniter-scala can't derive, which it uses for them in the types it derives too.
    */
  given unit: Json[Unit]         = new Json(Codecs.unit)
  given duration: Json[Duration] = new Json(Codecs.duration)

  /**
    * The format of any other type, whose codec jsoniter-scala derives.
    */
  inline given derived: [A] => Json[A] = {
    import Codecs.given
    // It writes every field, and reads it as it is, so that a field doesn't get its default back after it was emptied, or
    // another value when its default changes. It reads maps and sets of any size, since it only reads what it wrote.
    new Json(
      JsonCodecMaker.make[A](
        CodecMakerConfig
          .withTransientDefault(false)
          .withTransientEmpty(false)
          .withTransientNone(false)
          .withUseDefaultForNullOrEmpty(false)
          .withMapMaxInsertNumber(Int.MaxValue)
          .withSetMaxInsertNumber(Int.MaxValue)
      )
    )
  }
}
