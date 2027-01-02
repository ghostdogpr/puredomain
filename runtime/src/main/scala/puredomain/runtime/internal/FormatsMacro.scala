package puredomain.runtime.internal

import scala.deriving.Mirror
import scala.quoted.*

import puredomain.{Decider, NotAllowed, Policy, StateKeeper, StateMachine, Transaction, View}
import puredomain.internal.{First, Members, StateIndex, StoredMember}
import puredomain.runtime.{Formats, Json}

object FormatsMacro {

  def derive[G: Type, W: Type](using Quotes): Expr[Formats[G, W]] = {
    import quotes.reflect.*

    var problems = List.empty[String]

    def abortUnknown(other: String): Nothing                    = report.errorAndAbort(
      s"The members of the model are unknown here, since its type lists $other, which isn't an object. Declare the model as a val whose type lists its objects, such as val Shop = Model(Order)."
    )
    // Deriving a codec for a type that isn't static can crash the compiler.
    def isStatic(one: Symbol): Boolean                          = one.isNoSymbol || ((one.isPackageDef || one.flags.is(Flags.Module)) && isStatic(one.maybeOwner))
    def show(t: TypeRepr): String                               = t.show(using Printer.TypeReprShortCode)
    def none[A: Type]: Expr[Json[A]]                            = '{ new Json[A](Codecs.none) }
    def format[A: Type](what: String): Expr[Json[A]]            = Implicits.search(TypeRepr.of[Json[A]]) match {
      case found: ImplicitSearchSuccess   => found.tree.asExprOf[Json[A]]
      case failure: ImplicitSearchFailure =>
        // An explanation can be long, and its first lines say what is missing.
        val why = failure.explanation.linesIterator.map(_.trim).filter(_.nonEmpty).take(2).mkString(" ")
        problems ::= s"$what, ${show(TypeRepr.of[A])}: $why"
        none[A]
    }
    def member(of: Symbol, name: String): TypeRepr              = of.termRef.select(of.moduleClass.typeMember(name)).dealias
    // Opaque types look abstract too, so an abstract flag alone cannot identify an omitted type.
    def isDeclared(t: TypeRepr): Boolean                        =
      !(t =:= TypeRepr.of[Nothing]) && (!t.typeSymbol.isAbstractType || t.typeSymbol.flags.is(Flags.Opaque))
    def nameOf(t: TypeRepr): String                             = t match {
      case one: TermRef    => one.name
      case ConstantType(c) => String.valueOf(c.value)
      case _               => t.typeSymbol.name.stripSuffix("$")
    }
    def instanceOf(t: TypeRepr): Expr[Any -> Boolean]           = t.asType match { case '[a] => '{ (x: Any) => x.isInstanceOf[a] } }
    def isNotAllowed(t: TypeRepr): Boolean                      = t <:< TypeRepr.of[NotAllowed[?, ?]]
    def passes(one: TypeRepr, t: TypeRepr): Boolean             =
      one.derivesFrom(t.typeSymbol) && (!isNotAllowed(t) || one.typeArgs.zip(t.typeArgs).forall((a, b) => passes(a.dealias, b.dealias)))
    def isA(t: TypeRepr, command: String): Expr[Any -> Boolean] = t match {
      case _ if t.isSingleton                                   => instanceOf(t)
      // A transaction can have those of several state machines.
      case AppliedType(_, List(state, sent)) if isNotAllowed(t) =>
        val (isState, isSent) = (isA(state.dealias, command), isA(sent.dealias, command))
        '{ { case NotAllowed(state, sent) => $isState(state) && $isSent(sent); case _ => false } }
      // Type arguments are erased, and two rejections whose types have the same name are refused below.
      case _ if t.typeSymbol.isClassDef                         => instanceOf(t.typeSymbol.typeRef.appliedTo(t.typeArgs.map(_ => TypeBounds.empty)))
      case _                                                    =>
        problems ::= s"a rejection of $command, ${show(t)}: it can't be told apart from the other ones when it is stored."
        '{ (_: Any) => false }
    }
    def usesDefaultName(one: Symbol): Boolean                   = one.moduleClass.fieldMember("storageName").owner == TypeRepr.of[StoredMember].typeSymbol

    // A transaction can reject with errors from several aggregates. Their stored names qualify the errors.
    def renamedRejection(t: TypeRepr): Option[Expr[String]] = {
      val (owner, name) = Members.rejectionParts(t)
      owner match {
        case Some(one) if one.typeRef <:< TypeRepr.of[StoredMember] && !usesDefaultName(one.companionModule) =>
          val part = Ref(one.companionModule).asExprOf[StoredMember]
          Some('{ Keys.nameOf($part) + ${ Expr("." + name) } })
        case _                                                                                               => None
      }
    }

    def outcomes(
      command: String,
      rejection: TypeRepr,
      reply: TypeRepr,
      inTransaction: Boolean = false
    )                                                                                  = {
      def tag(t: TypeRepr): String = if (inTransaction) Members.nameOfRejection(t) else nameOf(t)
      // Two groups of rejections can share one.
      val distinct                 =
        Members.union(rejection).filter(isDeclared).foldLeft(List.empty[TypeRepr])((all, t) => if (all.exists(_ =:= t)) all else all :+ t)
      // A rejection is stored as the first type that matches it, so a type comes before those that it extends.
      val rejections               = distinct.sortBy(t => if (t.isSingleton) 0 else distinct.count(_.derivesFrom(t.typeSymbol)))
      val renamed                  = if (inTransaction) rejections.flatMap(t => renamedRejection(t).map(t -> _)).toMap else Map.empty[TypeRepr, Expr[String]]
      rejections.filterNot(renamed.contains).groupBy(tag).foreach { (name, same) =>
        if (same.sizeIs > 1)
          problems ::= s"a rejection of $command, $name: it is the name of ${same.size} of its rejections, which are stored by name. Rename one."
      }
      rejections.filterNot(_.isSingleton).foreach { t =>
        rejections
          .find(one => one.typeArgs.nonEmpty && passes(one, t) && !(one <:< t))
          .foreach { one =>
            val (name, other) = (Members.nameOfRejection(t), Members.nameOfRejection(one))
            problems ::= s"a rejection of $command, $name: it can't be told apart from $other when it is stored."
          }
      }
      val stored                   = rejections.map { t =>
        val is    = if (rejections.sizeIs == 1) '{ (_: Any) => true } else isA(t, command)
        val label = renamed.getOrElse(t, Expr(tag(t)))
        t.asType match { case '[e] => '{ new Formats.Rejection($label, $is, ${ format[e](s"a rejection of $command") }) } }
      }
      val replied                  = reply.asType match {
        case '[Nothing] => none[Nothing]
        case '[a]       => format[a](s"the reply of $command")
      }
      '{ new Formats.Outcomes($replied, ${ Expr.ofList(stored) }) }
    }
    def byCommand[T: Type, C[+_, +_]: Type](name: String): Expr[T -> Formats.Outcomes] =
      Expr.summon[Mirror.SumOf[T]] match {
        case Some('{ $m: Mirror.SumOf[T] { type MirroredElemTypes = cases } }) =>
          val each = Members.elements(TypeRepr.of[cases]).map { t =>
            val command = s"$name.${nameOf(t)}"
            (t.asType.runtimeChecked match {
              case '[c] if Expr.summon[Mirror.SumOf[c]].isDefined => '{ ${ byCommand[c, C](name) }.asInstanceOf[Any -> Formats.Outcomes] }
              case '[C[e, a]]                                     =>
                val one = outcomes(command, TypeRepr.of[e], TypeRepr.of[a])
                '{ val formats = $one; (_: Any) => formats }
            }): Expr[Any -> Formats.Outcomes]
          }
          '{ val all = Vector(${ Varargs(each) }*); (command: T) => all($m.ordinal(command))(command) }
        case _                                                                 =>
          problems ::= s"$name's Command: its commands are unknown, since it isn't an enum or a sealed type."
          '{ (_: T) => new Formats.Outcomes(${ none[Nothing] }, Nil) }
      }
    def aggregate(one: Symbol): Expr[Formats.Aggregate[?, ?, ?, ?, ?]]                 = {
      val name               = one.name
      def is[A: Type]        = one.termRef <:< TypeRepr.of[A]
      def part(name: String) = member(one, name).asType
      val event              = member(one, "Event")
      (part("Context"), part("Id"), part("State"), event.asType, part("AnyCommand")).runtimeChecked match {
        case ('[context], '[id], '[state], '[ev], '[command]) =>
          val contexts = format[context](s"$name's context")
          val ids      = format[id](s"$name's Id")
          val states   = format[state](s"$name's State")
          val events   = if (isDeclared(event)) format[ev](s"$name's Event") else none[ev]
          val commands = format[command](s"$name's Command")
          val results  =
            if (is[StateMachine[?, ?]]) {
              val error = member(one, "Error")
              val known = one.termRef.select(one.moduleClass.typeMember("NotAllowed"))
              val each  = outcomes(name, OrType(known, error), TypeRepr.of[Unit])
              '{ val formats = $each; (_: command) => formats }
            } else
              one.termRef.select(one.moduleClass.typeMember("Command")).asType.runtimeChecked match {
                case '[type c[+_, +_]; c] => byCommand[command, c](name)
              }
          val itself   = Ref(one).asExprOf[
            Decider { type Context = context; type Id = id; type State = state; type Event = ev; type AnyCommand = command }
          ]
          '{
            new Formats.Aggregate[context, id, state, ev, command](
              $itself,
              $contexts,
              $ids,
              $states,
              $events,
              $commands,
              $results,
              ${ indexes[state](one) }
            )
          }
      }
    }
    def indexes[S: Type](one: Symbol): Expr[List[Formats.Index[S, ?]]]                 =
      Expr.ofList(one.moduleClass.fieldMembers.flatMap { field =>
        one.termRef.memberType(field).widen.asType match {
          case '[StateIndex[g, k, a]] =>
            val index = Ref(one).select(field).asExprOf[StateIndex[StateKeeper { type State = S }, k, ?]]
            Some('{ new Formats.Index[S, k](${ Expr(field.name) }, $index, ${ format[k](s"the keys of ${one.name}'s ${field.name}") }) })
          case _                      => None
        }
      })
    def transaction(one: Symbol): Expr[Formats.Transaction[?]]                         =
      member(one, "Command").asType match {
        case '[command] =>
          val each = outcomes(one.name, member(one, "Error"), member(one, "Reply"), inTransaction = true)
          '{
            val outcome = $each
            new Formats.Transaction[command](
              ${ Ref(one).asExprOf[Transaction[?] { type Command = command }] },
              ${ format[command](s"${one.name}'s Command") },
              _ => outcome
            )
          }
      }
    def view(one: Symbol): Expr[Formats.View[?, ?]]                                    =
      (member(one, "Key").asType, member(one, "Value").asType).runtimeChecked match {
        case ('[key], '[value]) =>
          val keys           = format[key](s"${one.name}'s keys")
          val (first, group) = TypeRepr.of[key].asType match {
            case '[(first, second)] =>
              (
                '{ (pair: (first, second)) => Some(pair._1) }.asExprOf[key -> Option[First[key]]],
                format[first](s"${one.name}'s keys").asExprOf[Json[First[key]]]
              )
            case _                  => ('{ (_: key) => None }, none[First[key]])
          }
          val values         = format[value](s"${one.name}'s values")
          '{ new Formats.View[key, value](${ Ref(one).asExprOf[View[key, value]] }, $keys, $first, $group, $values) }
      }

    val (transactions, aggregates) = Members.objects(TypeRepr.of[G])(abortUnknown).partition(_.termRef <:< TypeRepr.of[Transaction[?]])
    val (policies, views)          = Members.objects(TypeRepr.of[W])(abortUnknown).partition(_.termRef <:< TypeRepr.of[Policy[?]])
    val members                    = aggregates ++ transactions ++ views ++ policies
    // An override can be computed, so the runtime checks the effective names before opening the store.
    members.filter(usesDefaultName).groupBy(_.name).foreach { (name, same) =>
      if (same.sizeIs > 1)
        report.errorAndAbort(
          s"The model lists ${same.map(_.fullName.replace("$", "")).mkString(" and ")}, which would both be stored as $name. Rename one."
        )
    }
    members.filterNot(isStatic).foreach { one =>
      problems ::= s"${one.name}: it is declared inside a class or a method. Declare it at the top level or in an object."
    }
    val formats                    = '{
      new Formats[G, W](
        ${ Expr.ofList(aggregates.filter(isStatic).map(aggregate)) },
        ${ Expr.ofList(transactions.filter(isStatic).map(transaction)) },
        ${ Expr.ofList(views.filter(isStatic).map(view)) }
      )
    }
    if (problems.nonEmpty) report.errorAndAbort(problems.reverse.distinct.mkString("This model can't be stored:\n- ", "\n- ", ""))
    formats
  }
}
