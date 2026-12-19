package crucible.runtime.internal

import scala.deriving.Mirror
import scala.quoted.*

import crucible.{EventSourced, Model, Policy, StateMachine, View}
import crucible.internal.Members
import crucible.runtime.{Formats, Json}

/**
  * Finds the [[Json]] of each type of a model at the user's `Runtime(Shop, store)`, and reports there everything that
  * prevents the runtime from running the model.
  */
object FormatsMacro {

  def derive[C: Type, G: Type, W: Type](using Quotes): Expr[Formats[C, G, W]] = {
    import quotes.reflect.*

    var problems = List.empty[String]

    def abortUnknown(other: String): Nothing                                        = report.errorAndAbort(
      s"The members of the model are unknown here, since its type lists $other, which isn't an object. Declare the model as a val whose type lists its objects, such as val Shop = Model[Customer](Order)."
    )
    // The codecs that jsoniter-scala derives for the types of a member that isn't static can crash the compiler.
    def isStatic(one: Symbol): Boolean                                              = one.isNoSymbol || ((one.isPackageDef || one.flags.is(Flags.Module)) && isStatic(one.maybeOwner))
    def show(t: TypeRepr): String                                                   = t.show(using Printer.TypeReprShortCode)
    def none[A: Type]: Expr[Json[A]]                                                = '{ new Json[A](Codecs.none) }
    def format[A: Type](what: String): Expr[Json[A]]                                = Implicits.search(TypeRepr.of[Json[A]]) match {
      case found: ImplicitSearchSuccess   => found.tree.asExprOf[Json[A]]
      case failure: ImplicitSearchFailure =>
        // An explanation can be long, and its first lines say what is missing.
        val why = failure.explanation.linesIterator.map(_.trim).filter(_.nonEmpty).take(2).mkString(" ")
        problems ::= s"$what, ${show(TypeRepr.of[A])}: $why"
        none[A]
    }
    def member(of: Symbol, name: String): TypeRepr                                  = of.termRef.select(of.moduleClass.typeMember(name)).dealias
    // Not a type that the object leaves abstract, such as the events of an aggregate that emits none. An opaque type looks
    // abstract too.
    def isDeclared(t: TypeRepr): Boolean                                            =
      !t.typeSymbol.isAbstractType || t.typeSymbol.flags.is(Flags.Opaque)
    def types(union: TypeRepr): List[TypeRepr]                                      = union.dealias match {
      case OrType(a, b)                    => types(a) ++ types(b)
      case t if t =:= TypeRepr.of[Nothing] => Nil
      case t if !isDeclared(t)             => Nil
      case t                               => List(t)
    }
    def nameOf(t: TypeRepr): String                                                 = t match {
      case one: TermRef    => one.name
      case ConstantType(c) => String.valueOf(c.value)
      case _               => t.typeSymbol.name.stripSuffix("$")
    }
    def instanceOf(t: TypeRepr): Expr[Any -> Boolean]                               = t.asType match { case '[a] => '{ (x: Any) => x.isInstanceOf[a] } }
    def isA(t: TypeRepr, command: String): Expr[Any -> Boolean]                     = t match {
      // The objects and the constants.
      case _ if t.isSingleton           => instanceOf(t)
      // Type arguments are erased, and the names of the types have been checked to differ.
      case _ if t.typeSymbol.isClassDef => instanceOf(t.typeSymbol.typeRef.appliedTo(t.typeArgs.map(_ => TypeBounds.empty)))
      case _                            =>
        problems ::= s"a rejection of $command, ${show(t)}: it can't be told apart from the other ones when it is stored."
        '{ (_: Any) => false }
    }
    def outcomes(command: String, rejection: TypeRepr, reply: TypeRepr)             = {
      val rejections = types(rejection)
      rejections.groupBy(nameOf).foreach { (name, same) =>
        if (same.sizeIs > 1)
          problems ::= s"a rejection of $command, $name: it is the name of ${same.size} of its rejections, which are stored by name. Rename one."
      }
      val stored     = rejections.map { t =>
        val is = if (rejections.sizeIs == 1) '{ (_: Any) => true } else isA(t, command)
        t.asType match { case '[e] => '{ new Formats.Rejection(${ Expr(nameOf(t)) }, $is, ${ format[e](s"a rejection of $command") }) } }
      }
      val replied    = reply.asType match {
        case '[Nothing] => none[Nothing]
        case '[a]       => format[a](s"the reply of $command")
      }
      '{ new Formats.Outcomes($replied, ${ Expr.ofList(stored) }) }
    }
    // The outcomes of each command of an aggregate, which declares them in what it extends.
    def byCommand[T: Type](base: Symbol, name: String): Expr[T -> Formats.Outcomes] = {
      def elements(t: TypeRepr): List[TypeRepr] = t.dealias match {
        case AppliedType(_, List(one, rest)) => one :: elements(rest)
        case _                               => Nil
      }
      Expr.summon[Mirror.SumOf[T]] match {
        case Some('{ $m: Mirror.SumOf[T] { type MirroredElemTypes = cases } }) =>
          val each = elements(TypeRepr.of[cases]).map { t =>
            val command = s"$name.${nameOf(t)}"
            (t.asType match {
              case '[c] if Expr.summon[Mirror.SumOf[c]].isDefined => '{ ${ byCommand[c](base, name) }.asInstanceOf[Any -> Formats.Outcomes] }
              case _                                              =>
                val one = t.baseType(base).typeArgs match {
                  case List(e, a) => outcomes(command, e, a)
                  case _          => outcomes(command, TypeRepr.of[Nothing], TypeRepr.of[Nothing])
                }
                '{ val formats = $one; (_: Any) => formats }
            }): Expr[Any -> Formats.Outcomes]
          }
          '{ val all = Vector(${ Varargs(each) }*); (command: T) => all($m.ordinal(command))(command) }
        case _                                                                 =>
          problems ::= s"$name's Command: its commands are unknown, since it isn't an enum or a sealed type."
          '{ (_: T) => new Formats.Outcomes(${ none[Nothing] }, Nil) }
      }
    }
    def aggregate(
      one: Symbol,
      context: Expr[Json[C]]
    ): Expr[Formats.Aggregate[C, ?, ?, ?, ?, ?]]                                    =
      if (member(one, "Context") =:= TypeRepr.of[Unit]) formatsOf[Unit](one, '{ new Json[Unit](Codecs.unit) }, '{ (_: C) => () })
      else formatsOf[C](one, context, '{ (context: C) => context })
    // The formats of an aggregate that reads an `X`.
    def formatsOf[X: Type](
      one: Symbol,
      context: Expr[Json[X]],
      contextOf: Expr[C -> X]
    ): Expr[Formats.Aggregate[C, ?, ?, ?, ?, ?]]                                    = {
      val name        = one.name
      def is[A: Type] = one.termRef <:< TypeRepr.of[A]
      val event       = member(one, "Event")
      (member(one, "Id").asType, member(one, "State").asType, event.asType, member(one, "AnyCommand").asType).runtimeChecked match {
        case ('[id], '[state], '[ev], '[command]) =>
          val ids      = format[id](s"$name's Id")
          // The state of an event-sourced instance is derived from its events.
          val states   = if (is[EventSourced[?, ?]]) none[state] else format[state](s"$name's State")
          val events   = if (isDeclared(event)) format[ev](s"$name's Event") else none[ev]
          val commands = format[command](s"$name's Command")
          val results  =
            if (is[StateMachine[?, ?]]) {
              val error = member(one, "Error")
              val known = one.termRef.select(one.moduleClass.typeMember("NotAllowed"))
              val each  = outcomes(name, if (isDeclared(error)) OrType(known, error) else known, TypeRepr.of[Unit])
              '{ val formats = $each; (_: command) => formats }
            } else byCommand[command](one.moduleClass.typeMember("Command"), name)
          val itself   = Ref(one).asExprOf[
            Model.Member[C] { type Context = X; type Id = id; type State = state; type Event = ev; type AnyCommand = command }
          ]
          '{
            new Formats.Aggregate[C, X, id, state, ev, command](
              $itself,
              ${ Expr(name) },
              $context,
              $contextOf,
              $ids,
              $states,
              $events,
              $commands,
              $results
            )
          }
      }
    }
    def view(one: Symbol): Expr[Formats.View[?, ?]]                                 =
      (member(one, "Key").asType, member(one, "Value").asType).runtimeChecked match {
        case ('[key], '[value]) =>
          '{
            new Formats.View[key, value](
              ${ Ref(one).asExprOf[View[key, value]] },
              ${ Expr(one.name) },
              ${ format[key](s"${one.name}'s keys") },
              ${ format[value](s"${one.name}'s values") }
            )
          }
      }

    val aggregates        = Members.objects(TypeRepr.of[G])(abortUnknown)
    val (policies, views) = Members.objects(TypeRepr.of[W])(abortUnknown).partition(_.termRef <:< TypeRepr.of[Policy[?]])
    (aggregates ++ views ++ policies).groupBy(_.name).foreach { (name, same) =>
      if (same.sizeIs > 1)
        report.errorAndAbort(
          s"The model lists ${same.map(_.fullName.replace("$", "")).mkString(" and ")}, which would both be stored as $name. Rename one."
        )
    }
    (aggregates ++ views ++ policies).filterNot(isStatic).foreach { one =>
      problems ::= s"${one.name}: it is declared inside a class or a method. Declare it at the top level or in an object."
    }
    // A quote that declared the val would have its own Quotes, which the functions above don't use.
    val formats           = ValDef.let(Symbol.spliceOwner, "context", format[C]("the context").asTerm) { context =>
      '{
        new Formats[C, G, W](
          ${ Expr.ofList(aggregates.filter(isStatic).map(aggregate(_, context.asExprOf[Json[C]]))) },
          ${ Expr.ofList(views.filter(isStatic).map(view)) }
        )
      }.asTerm
    }
    if (problems.nonEmpty) report.errorAndAbort(problems.reverse.distinct.mkString("This model can't be stored:\n- ", "\n- ", ""))
    formats.asExprOf[Formats[C, G, W]]
  }
}
