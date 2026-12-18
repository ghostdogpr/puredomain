package app

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream, Serializable}
import java.util.Base64

import crucible.runtime.Store

/**
  * Encodes an `A` as a text, which `text` encodes for the store.
  */
final class Text[A, V](text: Store.Format[String, V]) extends Store.Format[A, V] {
  def encode(value: A): V  = {
    val bytes = new ByteArrayOutputStream
    val out   = new ObjectOutputStream(bytes)
    out.writeObject(value)
    out.close()
    text.encode(Base64.getEncoder.encodeToString(bytes.toByteArray))
  }
  def decode(stored: V): A =
    new ObjectInputStream(new ByteArrayInputStream(Base64.getDecoder.decode(text.decode(stored)))).readObject().asInstanceOf[A]
}

object Text {
  given encoded: [A <: Serializable | AnyVal, V] => (text: Store.Format[String, V]) => Text[A, V] = new Text[A, V](text)
}
