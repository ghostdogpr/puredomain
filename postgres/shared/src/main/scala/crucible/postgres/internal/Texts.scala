package crucible.postgres.internal

import java.nio.charset.StandardCharsets.UTF_8

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker

import crucible.runtime.Json
import crucible.runtime.Store.Record

/**
  * The JSON texts that the store writes besides those of a model: its records, and the lists of texts that it gives
  * Postgres.
  */
private[postgres] object Texts {

  /**
    * A JSON text that is written and read as it is, so that a record gives back the same text.
    */
  object Raw {
    opaque type Text = String

    given JsonValueCodec[Text] {
      def nullValue: Text                                  = "null"
      def encodeValue(raw: Text, out: JsonWriter): Unit    = out.writeRawVal(raw.getBytes(UTF_8))
      def decodeValue(in: JsonReader, default: Text): Text = new String(in.readRawValAsBytes(), UTF_8)
    }

    def records(codec: JsonValueCodec[Record[Text]]): Json[Record[String]] = Json.codec(using codec)
  }

  val records: Json[Record[String]] = Raw.records(JsonCodecMaker.make[Record[Raw.Text]])

  private val strings: Json[List[String]] = Json.codec(using JsonCodecMaker.make[List[String]])

  def array(texts: List[String]): String = strings.encode(texts)
}
