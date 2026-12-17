package crucible.runtime.internal

import scala.deriving.Mirror
import scala.quoted.*

import crucible.{EventSourced, Model, Policy, StateMachine, View}
import crucible.internal.Members
import crucible.runtime.Formats
import crucible.runtime.Store.Format

/**
  * Finds the format of each type of a model at the user's `Runtime(Shop, store)`, and reports there everything that
  * prevents the runtime from running the model.
  */
object FormatsMacro {

  def derive[C: Type, G: Type, W: Type, V: Type, F[_]: Type](using Quotes): Expr[Formats[C, G, W, V, F]] = {
    import quotes.reflect.*

    var problems = List.empty[String]

    def unknown(other: String): Nothing                                                = report.errorAndAbort(
      s"The members of the model are unknown here, since its type lists $other, which isn't an object. Declare the model as a val whose type lists its objects, such as val Shop = Model[Customer](Order)."
    )
    def shown(t: TypeRepr): String                                                     = t.show(using Printer.TypeReprShortCode)
    def none[A: Type]: Expr[Format[A, V]]                                              = '{ Formats.none[A, V] }
    def format[A: Type](what: String): Expr[Format[A, V]]                              = Implicits.search(TypeRepr.of[F[A]].dealias) match {
      case found: ImplicitSearchSuccess   => found.tree.asExprOf[Format[A, V]]
      case failure: ImplicitSearchFailure =>
        // An explanation can be long, such as the log of a derivation, whose first lines say what is missing. One that only
        // repeats the type that was searched says nothing more.
        val lines = failure.explanation.linesIterator.map(_.trim).filter(_.nonEmpty).take(2).toList
        val why   =
          if (lines.exists(l => l.startsWith("no implicit values") || l.startsWith("Found:"))) "the store has no format for it."
          else lines.mkString(" ")
        problems ::= s"$what, ${shown(TypeRepr.of[A])}: $why"
        none[A]
    }
    def member(of: Symbol, name: String): TypeRepr                                     = of.termRef.select(of.moduleClass.typeMember(name)).dealias
    // Not a type that the object leaves abstract, such as the events of an aggregate that emits none. An opaque type looks
    // abstract too.
    def declared(t: TypeRepr): Boolean                                                 =
      !t.typeSymbol.isAbstractType || t.typeSymbol.flags.is(Flags.Opaque)
    def types(union: TypeRepr): List[TypeRepr]                                         = union.dealias match {
      case OrType(a, b)                    => types(a) ++ types(b)
      case t if t =:= TypeRepr.of[Nothing] => Nil
      case t if !declared(t)               => Nil
      case t                               => List(t)
    }
    def nameOf(t: TypeRepr): String                                                    = t match {
      case one: TermRef    => one.name
      case ConstantType(c) => String.valueOf(c.value)
      case _               => t.typeSymbol.name.stripSuffix("$")
    }
    def instanceOf(t: TypeRepr): Expr[Any -> Boolean]                                  = t.asType match { case '[a] => '{ (x: Any) => x.isInstanceOf[a] } }
    def isA(t: TypeRepr, command: String): Expr[Any -> Boolean]                        = t match {
      // The objects and the constants.
      case _ if t.isSingleton           => instanceOf(t)
      // Type arguments are erased, and the names of the types have been checked to differ.
      case _ if t.typeSymbol.isClassDef => instanceOf(t.typeSymbol.typeRef.appliedTo(t.typeArgs.map(_ => TypeBounds.empty)))
      case _                            =>
        problems ::= s"a rejection of $command, ${shown(t)}: it can't be told apart from the other ones when it is stored."
        '{ (_: Any) => false }
    }
    def outcomes(command: String, rejection: TypeRepr, reply: TypeRepr)                = {
      val rejections = types(rejection)
      rejections.groupBy(nameOf).foreach { (name, same) =>
        if (same.sizeIs > 1)
          problems ::= s"a rejection of $command, $name: it is the name of ${same.size} of its rejections, which are stored by name. Rename one."
      }
      val stored     = rejections.map { t =>
        val is = if (rejections.sizeIs == 1) '{ (_: Any) => true } else isA(t, command)
        t.asType match { case '[e] => '{ new Formats.Rejection[V, e](${ Expr(nameOf(t)) }, $is, ${ format[e](s"a rejection of $command") }) } }
      }
      val replied    = reply.asType match {
        case '[Nothing] => none[Nothing]
        case '[a]       => format[a](s"the reply of $command")
      }
      '{ new Formats.Outcomes[V]($replied, ${ Expr.ofList(stored) }) }
    }
    // The outcomes of each command of an aggregate, which declares them in what it extends.
    def byCommand[T: Type](base: Symbol, name: String): Expr[T -> Formats.Outcomes[V]] = {
      def elements(t: TypeRepr): List[TypeRepr] = t.dealias match {
        case AppliedType(_, List(one, rest)) => one :: elements(rest)
        case _                               => Nil
      }
      Expr.summon[Mirror.SumOf[T]] match {
        case Some('{ $m: Mirror.SumOf[T] { type MirroredElemTypes = cases } }) =>
          val each = elements(TypeRepr.of[cases]).map { t =>
            val command = s"$name.${nameOf(t)}"
            (t.asType match {
              case '[c] if Expr.summon[Mirror.SumOf[c]].isDefined => '{ ${ byCommand[c](base, name) }.asInstanceOf[Any -> Formats.Outcomes[V]] }
              case _                                              =>
                val one = t.baseType(base).typeArgs match {
                  case List(e, a) => outcomes(command, e, a)
                  case _          => outcomes(command, TypeRepr.of[Nothing], TypeRepr.of[Nothing])
                }
                '{ val formats = $one; (_: Any) => formats }
            }): Expr[Any -> Formats.Outcomes[V]]
          }
          '{ val all = Vector(${ Varargs(each) }*); (command: T) => all($m.ordinal(command))(command) }
        case _                                                                 =>
          problems ::= s"$name's Command: its commands are unknown, since it isn't an enum or a sealed type."
          '{ (_: T) => new Formats.Outcomes[V](Formats.none[Nothing, V], Nil) }
      }
    }
    def aggregate(one: Symbol): Expr[Formats.Aggregate[C, V, ?, ?, ?, ?]]              = {
      val name        = one.name
      def is[A: Type] = one.termRef <:< TypeRepr.of[A]
      val event       = member(one, "Event")
      (member(one, "Id").asType, member(one, "State").asType, event.asType, member(one, "AnyCommand").asType).runtimeChecked match {
        case ('[id], '[state], '[ev], '[command]) =>
          val ids      = format[id](s"$name's Id")
          // The state of an event-sourced instance is derived from its events.
          val states   = if (is[EventSourced[?, ?]]) none[state] else format[state](s"$name's State")
          val events   = if (declared(event)) format[ev](s"$name's Event") else none[ev]
          val commands = format[command](s"$name's Command")
          val results  =
            if (is[StateMachine[?, ?]]) {
              val error = member(one, "Error")
              val known = one.termRef.select(one.moduleClass.typeMember("NotAllowed"))
              val each  = outcomes(name, if (declared(error)) OrType(known, error) else known, TypeRepr.of[Unit])
              '{ val formats = $each; (_: command) => formats }
            } else byCommand[command](one.moduleClass.typeMember("Command"), name)
          val itself   = Ref(one).asExprOf[Model.Member[C] { type Id = id; type State = state; type Event = ev; type AnyCommand = command }]
          '{ new Formats.Aggregate[C, V, id, state, ev, command]($itself, ${ Expr(name) }, $ids, $states, $events, $commands, $results) }
      }
    }
    def view(one: Symbol): Expr[Formats.View[V, ?, ?]]                                 =
      (member(one, "Key").asType, member(one, "Value").asType).runtimeChecked match {
        case ('[key], '[value]) =>
          '{
            new Formats.View[V, key, value](
              ${ Ref(one).asExprOf[View[key, value]] },
              ${ Expr(one.name) },
              ${ format[key](s"${one.name}'s keys") },
              ${ format[value](s"${one.name}'s values") }
            )
          }
      }

    if (!declared(TypeRepr.of[F[Unit]]))
      report.errorAndAbort(
        "The type of the store doesn't say how it stores values. Give the runtime a store whose type is its own, such as InMemoryStore, instead of Store."
      )
    val aggregates        = Members.objects(TypeRepr.of[G])(unknown)
    val (policies, views) = Members.objects(TypeRepr.of[W])(unknown).partition(_.termRef <:< TypeRepr.of[Policy[?]])
    if (policies.nonEmpty && !Backend.runsPolicies)
      report.errorAndAbort(s"This runtime doesn't run policies yet. Leave ${policies.map(_.name).mkString(" and ")} out of the model.")
    (aggregates ++ views ++ policies).groupBy(_.name).foreach { (name, same) =>
      if (same.sizeIs > 1)
        report.errorAndAbort(
          s"The model lists ${same.map(_.fullName.replace("$", "")).mkString(" and ")}, which would both be stored as $name. Rename one."
        )
    }
    val formats           = '{
      new Formats[C, G, W, V, F](
        ${ format[C]("the context") },
        ${ Expr.ofList(aggregates.map(aggregate)) },
        ${ Expr.ofList(views.map(view)) }
      )
    }
    if (problems.nonEmpty) report.errorAndAbort(problems.reverse.distinct.mkString("This model can't be stored:\n- ", "\n- ", ""))
    formats
  }
}
