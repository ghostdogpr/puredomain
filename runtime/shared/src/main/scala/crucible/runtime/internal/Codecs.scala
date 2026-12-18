package crucible.runtime.internal

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}

import crucible.Duration

/**
  * The codecs of the types of models that jsoniter-scala can't derive: `Unit`, which is the context and the reply of many
  * models, and `Duration`, whose constructor is private to crucible. It is public because the derived format, which is
  * inlined in the application, imports it.
  */
object Codecs {
  given unit: JsonValueCodec[Unit] {
    def nullValue: Unit                                  = ()
    def encodeValue(value: Unit, out: JsonWriter): Unit  = {
      out.writeObjectStart()
      out.writeObjectEnd()
    }
    def decodeValue(in: JsonReader, default: Unit): Unit = in.skip()
  }

  given duration: JsonValueCodec[Duration] {
    def nullValue: Duration                                      = Duration(0L)
    def encodeValue(value: Duration, out: JsonWriter): Unit      = out.writeVal(value.millis)
    def decodeValue(in: JsonReader, default: Duration): Duration = Duration(in.readLong())
  }
}
