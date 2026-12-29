package puredomain.runtime.internal

import java.math.MathContext

import scala.compiletime.summonFrom

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import puredomain.Duration

// Derived formats inline these codecs into applications, so they must be public. The default BigDecimal codec rounds
// on read.
object Codecs {
  val unit: JsonValueCodec[Unit] = new JsonValueCodec[Unit] {
    def nullValue: Unit                                  = ()
    def encodeValue(value: Unit, out: JsonWriter): Unit  = {
      out.writeObjectStart()
      out.writeObjectEnd()
    }
    def decodeValue(in: JsonReader, default: Unit): Unit = in.skip()
  }

  val duration: JsonValueCodec[Duration] = JsonCodecMaker.make(CodecMakerConfig.withInlineOneValueClasses(true))

  val bigDecimal: JsonValueCodec[BigDecimal] = new JsonValueCodec[BigDecimal] {
    def nullValue: BigDecimal                                        = BigDecimal(0)
    def encodeValue(value: BigDecimal, out: JsonWriter): Unit        = out.writeVal(value)
    // `exact` restores the default context, unless the number has more digits. Later operations round to this context.
    def decodeValue(in: JsonReader, default: BigDecimal): BigDecimal =
      BigDecimal.exact(in.readBigDecimal(default, MathContext.UNLIMITED, Int.MaxValue, Int.MaxValue).bigDecimal)
  }

  inline def find[A](default: JsonValueCodec[A]): JsonValueCodec[A] = summonFrom {
    case codec: JsonValueCodec[A] => codec
    case _                        => default
  }

  // For a type without values, such as the events of an aggregate that has none.
  def none[A]: JsonValueCodec[A] = new JsonValueCodec[A] {
    def nullValue: A                                 = refuse
    def encodeValue(value: A, out: JsonWriter): Unit = refuse
    def decodeValue(in: JsonReader, default: A): A   = refuse
    private def refuse: Nothing                      = throw new IllegalArgumentException("This type has no values.")
  }
}
