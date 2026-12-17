package app

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream, Serializable}
import java.util.Base64

import scala.runtime.ModuleSerializationProxy

import crucible.Decider
import crucible.runtime.Store

/**
  * Encodes an `A` as a text, which `text` encodes for the store.
  */
final class Text[A, V](text: Store.Format[String, V]) extends Store.Format[A, V] {
  def encode(value: A): V  = {
    val bytes = new ByteArrayOutputStream
    val out   = new ObjectOutputStream(bytes) {
      enableReplaceObject(true)
      // A NotAllowed refers to its state machine, which is an object.
      override def replaceObject(value: Any): AnyRef = value match {
        case aggregate: Decider => new ModuleSerializationProxy(aggregate.getClass)
        case other              => other.asInstanceOf[AnyRef]
      }
    }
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
