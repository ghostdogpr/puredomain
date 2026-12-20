package crucible.runtime.internal

import java.math.MathContext

import scala.compiletime.summonFrom

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import crucible.Duration

/**
  * The codecs of the types of models that jsoniter-scala can't derive: `Unit`, which is the context and the reply of many
  * models, and `Duration`, whose constructor only crucible can call. It also has that of `BigDecimal`, since the derived one rounds
  * what it reads. It is public because the derived format, which is inlined in the application, uses it.
  */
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
    // It has the default context again, which its later operations round to, unless it has more digits.
    def decodeValue(in: JsonReader, default: BigDecimal): BigDecimal =
      BigDecimal.exact(in.readBigDecimal(default, MathContext.UNLIMITED, Int.MaxValue, Int.MaxValue).bigDecimal)
  }

  /**
    * The codec of `A` that is given where this is inlined, or `default` if there is none.
    */
  inline def find[A](default: JsonValueCodec[A]): JsonValueCodec[A] = summonFrom {
    case codec: JsonValueCodec[A] => codec
    case _                        => default
  }

  /**
    * The codec of a type without values, such as the events of an aggregate that declares none.
    */
  def none[A]: JsonValueCodec[A] = new JsonValueCodec[A] {
    def nullValue: A                                 = refuse
    def encodeValue(value: A, out: JsonWriter): Unit = refuse
    def decodeValue(in: JsonReader, default: A): A   = refuse
    private def refuse: Nothing                      = throw new IllegalArgumentException("This type has no values.")
  }
}
