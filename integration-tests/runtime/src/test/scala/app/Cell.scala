package app

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}

import puredomain.*

// Its state has its own codec, which fails to encode or to decode some values.
object Cell extends Aggregate[String, Unit] {
  enum State {
    case Text(text: String)
    case WriteFailure, ReadFailure
  }

  object State {
    given JsonValueCodec[State] {
      def nullValue: State                                   = Text("")
      def encodeValue(value: State, out: JsonWriter): Unit   = value match {
        case Text(text)   => out.writeVal(text)
        // A number can't be read back as a text.
        case ReadFailure  => out.writeVal(0)
        case WriteFailure => throw new IllegalArgumentException("no encoding")
      }
      def decodeValue(in: JsonReader, default: State): State = Text(in.readString(""))
    }
  }

  enum Command[+E, +A] {
    case Set(state: State) extends Command[Nothing, Unit]
  }

  def initial: State = State.Text("empty")

  def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
    case Command.Set(state) => set(state)
  }

  def content(id: Id): Query[Nothing, State] = query(id)(state)
}

val Cells = Model(Cell)
