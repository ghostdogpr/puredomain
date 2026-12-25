package puredomain.internal

import scala.quoted.*

import purelogic.{Abort, StateReader, Writer}

import puredomain.*
import puredomain.internal.Members.union
import puredomain.internal.TransitionTrees.{peel, transitions}

// Reads a state machine from the user's code and returns the code that builds its Machine. Every problem becomes a
// compile error at the user's line.
private[puredomain] object MachineReader {

  private enum Family(val label: String) {
    case States   extends Family("states")
    case Commands extends Family("commands")
    case Errors   extends Family("errors")

    // States and commands are told apart by their types, so their cases must be disjoint. Errors only label the graph.
    def isDisjoint: Boolean = this != Errors
  }

  final class Reader[S: Type, C: Type, E: Type](using val q: Quotes) {
    import q.reflect.*

    final private case class Case(symbol: Symbol, tpe: TypeRepr) { def name: String = symbol.name }

    private def position(s: Symbol): Position = s.pos.getOrElse(Position.ofMacroExpansion)

    private def caseOf(c: Symbol, parent: TypeRepr): Case = Case(
      c,
      c.declaredTypes.filter(_.isTypeParam) match {
        case params if params.nonEmpty && !c.isTerm => reachedType(c, parent).appliedTo(params.map(_ => TypeBounds.empty))
        case _                                      => reachedType(c, parent)
      }
    )

    // The type of `symbol` as seen from outside the objects that hold it, which is where the generated code is.
    // `parent` is a type that the state machine names.
    private def reachedType(symbol: Symbol, parent: TypeRepr): TypeRepr = {
      val holder = symbol.owner
      parent match {
        case AppliedType(constructor, _)                                                  => reachedType(symbol, constructor)
        case TypeRef(prefix, _) if holder.isClassDef && holder == parent.typeSymbol.owner => prefix.select(symbol)
        case _ if holder.flags.is(Flags.Module) && !holder.flags.is(Flags.Package)        => reachedType(holder.companionModule, parent).select(symbol)
        case _                                                                            => if (symbol.isTerm) symbol.termRef else symbol.typeRef
      }
    }

    private def isGrouping(symbol: Symbol): Boolean =
      symbol.flags.is(Flags.Sealed) && (symbol.flags.is(Flags.Abstract) || symbol.flags.is(Flags.Trait))

    private def casesOf(t: TypeRepr, family: Family): List[Case] = {
      // Phase[Draft] doesn't have the cases of Phase[A] that extend Phase[Paid].
      def isPossible(c: Case): Boolean       = t.dealias match {
        case applied: AppliedType => c.tpe <:< applied || (c.tpe.typeArgs.nonEmpty && applies(c, applied))
        case _                    => true
      }
      def leaves(symbol: Symbol): List[Case] = symbol.children.flatMap { c =>
        // A sealed type with a local or anonymous subclass lists itself as a child.
        if (c == symbol)
          report.errorAndAbort(
            s"A local or anonymous class extends ${c.name}, so its ${family.label} aren't all known: declare each as a case.",
            position(c)
          )
        else if (isGrouping(c)) leaves(c)
        else if (!family.isDisjoint) List(caseOf(c, t.dealias))
        else if (c.isClassDef && c.flags.is(Flags.Sealed))
          report.errorAndAbort(
            s"${c.name} must be abstract or final, so that each of the ${family.label} is one case.",
            position(c)
          )
        else if (c.flags.is(Flags.Trait))
          report.errorAndAbort(
            s"${c.name} must be sealed, so that each of the ${family.label} is one case.",
            position(c)
          )
        else List(caseOf(c, t.dealias))
      }
      val symbol                             = t.dealias.typeSymbol
      if (!isGrouping(symbol) && !symbol.flags.is(Flags.Enum))
        report.errorAndAbort(
          s"${show(t)} must be an enum, a sealed trait or a sealed abstract class, so that its ${family.label} are known.",
          position(symbol)
        )
      // A case under two sealed groups is reached twice.
      val cases                              = leaves(symbol).distinctBy(_.symbol).filter(isPossible)
      if (family.isDisjoint) cases.foreach { c =>
        cases.find(d => d.symbol != c.symbol && c.tpe <:< d.tpe).foreach { d =>
          report.errorAndAbort(
            s"${c.name} extends ${d.name}, another of the ${family.label}, so that a value of it would be both: each of the ${family.label} must be one case.",
            position(c.symbol)
          )
        }
      }
      cases
    }

    private def distinctCases(cases: List[Case], family: Family): List[Case] = {
      val each = cases.foldLeft(List.empty[Case])((kept, c) => if (kept.exists(_.tpe =:= c.tpe)) kept else kept :+ c)
      each.groupBy(_.name).values.flatMap(_.distinctBy(_.symbol).drop(1)).foreach { c =>
        report.error(
          s"Another of the ${family.label} is named ${c.name}: give it another name, since the graph names them.",
          position(c.symbol)
        )
      }
      each
    }

    private val states: List[Case]   = distinctCases(casesOf(TypeRepr.of[S], Family.States), Family.States)
    private val commands: List[Case] = distinctCases(casesOf(TypeRepr.of[C], Family.Commands), Family.Commands)
    private val errors: List[Case]   = distinctCases(errorsOf(TypeRepr.of[E]), Family.Errors)

    private def errorsOf(t: TypeRepr): List[Case] = union(t).flatMap {
      case d: TermRef                    => List(Case(d.termSymbol, d))
      case d if isGrouping(d.typeSymbol) => casesOf(d, Family.Errors)
      case d                             => List(Case(d.typeSymbol, d))
    }

    private def within(all: List[Case], t: TypeRepr): List[Case] =
      union(t).flatMap(d => all.filter(c => c.tpe <:< d || d <:< c.tpe || applies(c, d))).distinct

    // An enum's singleton case also has the enum's type, so only an applied type counts as a generic group.
    private def applies(c: Case, d: TypeRepr): Boolean = d match {
      case _: AppliedType => c.tpe.derivesFrom(d.typeSymbol) && d <:< c.tpe.baseType(d.typeSymbol)
      case _              => false
    }

    // A rejection that no case matches keeps its type as a label, so that the graph never hides it.
    private def labels(t: TypeRepr): List[String] = union(t).flatMap { d =>
      within(errors, d) match {
        case Nil if d <:< TypeRepr.of[E] => List(d.show(using Printer.TypeReprShortCode))
        case cases                       => cases.map(_.name)
      }
    }.distinct

    // The compiler ascribes a new enum case to the enum. `peel` removes the ascription, which gives the type of the
    // case.
    private def caseFor(all: List[Case], t: Term): Option[Case] = peel(t) match {
      case Inlined(_, _, body) => caseFor(all, body)
      case term                =>
        val tpe = term.tpe.widenByName
        all.find(c => if (c.tpe.isSingleton) tpe <:< c.tpe else tpe.typeSymbol == c.symbol)
    }

    // The cases that `t` can be, or none when its type is only known to be the `whole` family.
    private def casesFor(all: List[Case], whole: TypeRepr, t: Term): List[Case] =
      caseFor(all, t).fold(if (whole <:< t.tpe.widen) Nil else within(all, t.tpe.widen))(List(_))

    // An expression inlined from an inline method is reported at the user's call.
    private def leaves(t: Term, call: Option[Position] = None): List[Leaf] = t match {
      case _ if t.tpe <:< TypeRepr.of[Nothing] => Nil
      case Inlined(None, _, body)              => leaves(body)
      case Inlined(Some(_), _, body)           => leaves(body, call.orElse(Some(t.pos)))
      case Block(_, e)                         => leaves(e, call)
      case If(_, a, b)                         => leaves(a, call) ++ leaves(b, call)
      case Match(_, cs)                        => cs.flatMap(c => leaves(c.rhs, call))
      case _                                   => List((term = t, at = call.getOrElse(t.pos)))
    }

    private type Leaf = (term: Term, at: Position)

    private def targets(leaf: Leaf): List[Case] = casesFor(states, TypeRepr.of[S], leaf.term) match {
      case Nil   =>
        report.errorAndAbort(
          s"Can't tell which state this is from its type, ${show(leaf.term.tpe.widen)}: build a case of ${TypeRepr.of[S].dealias.typeSymbol.name} here or ascribe it a case or a union of cases. To stay in the state, return state.",
          leaf.at
        )
      case cases => cases
    }

    // Inlining binds arguments to vals, or to defs when they are by-name. These are followed back to the argument.
    private def rejections(body: Tree): List[String] = {
      val abort                                                      = TypeRepr.of[Abort[?]].typeSymbol
      val either                                                     = TypeRepr.of[Either[?, ?]].typeSymbol
      val nodes                                                      = trees(body)
      // A call of an inline rule is a function whose body is the rule's, applied to the capabilities of the caller.
      def parametersOf(function: Term): List[Symbol]                 = peel(function) match {
        case Inlined(_, _, e) => parametersOf(e)
        case Lambda(ps, _)    => ps.map(_.symbol)
        case _                => Nil
      }
      val proxies                                                    = nodes.flatMap {
        case Apply(Select(function, "apply"), args)                           => parametersOf(function).zip(args)
        case v @ ValDef(_, _, Some(rhs)) if !v.symbol.flags.is(Flags.Mutable) => List(v.symbol -> rhs)
        case d @ DefDef(_, Nil, _, Some(rhs))                                 => List(d.symbol -> rhs)
        case _                                                                => Nil
      }.toMap
      // What functions inside the body receive, such as an Abort whose rejections are handled there.
      val received                                                   = nodes.collect { case d: DefDef => d.termParamss.flatMap(_.params.map(_.symbol)) }.flatten.toSet
      def resolve(t: Term): Term                                     = peel(t) match {
        case ref: Ident => proxies.get(ref.symbol).fold(ref)(resolve)
        case other      => other
      }
      def isReceived(t: Term): Boolean                               = received(resolve(t).symbol)
      def isLocal(method: Term): Boolean                             = method match {
        case Select(receiver, _) => isReceived(receiver)
        case TypeApply(fn, _)    => isLocal(fn)
        case _                   => false
      }
      def abortsOf(method: TypeRepr, args: List[Term]): List[String] = method.widen match {
        case MethodType(_, params, result) =>
          params
            .map(_.widenByName.dealias)
            .zip(args)
            .collect { case (AppliedType(tycon, List(x)), arg) if tycon.typeSymbol == abort && !isReceived(arg) => labels(x) }
            .flatten ++ abortsOf(result, args.drop(params.size))
        case _                             => Nil
      }
      // A method can call itself, so each is followed once.
      def errorsIn(t: Term, seen: Set[Symbol]): List[String]         = leaves(t).flatMap { leaf =>
        caseFor(errors, leaf.term).map(_.name).map(List(_)).getOrElse {
          val error = peel(leaf.term)
          proxies.get(error.symbol).filterNot(_ => seen(error.symbol)).fold(labels(error.tpe.widen))(errorsIn(_, seen + error.symbol))
        }
      }
      nodes.flatMap {
        case Apply(fn, _) if fn.symbol.owner == abort && isLocal(fn)                => Nil
        case Apply(fn, _ :+ last) if fn.symbol.owner == abort                       =>
          // The branches of an `if` can be a Left and a Right, whose union has no type arguments.
          if (fn.symbol.name == "extractEither") union(resolve(last).tpe.widen).map(_.baseType(either)).flatMap {
            case AppliedType(_, List(left, _)) => labels(left)
            case _                             => Nil
          }
          else errorsIn(last, Set.empty)
        case Apply(Select(function, "apply"), _) if parametersOf(function).nonEmpty => Nil
        case Apply(fn, args)                                                        => abortsOf(fn.tpe, args)
        case Unapply(fn, givens, _)                                                 =>
          fn.tpe.widen match {
            case MethodType(_, _, result) => abortsOf(result, givens)
            case _                        => Nil
          }
        case _                                                                      => Nil
      }.distinct
    }

    private def trees(t: Tree): List[Tree] = new TreeAccumulator[List[Tree]] {
      def foldTree(acc: List[Tree], tree: Tree)(owner: Symbol): List[Tree] = foldOverTree(tree :: acc, tree)(owner)
    }.foldTree(Nil, t)(Symbol.spliceOwner).reverse

    private def matchesOf(all: List[Case], whole: TypeRepr, wildcard: List[Case])(p: Tree): MachineAnalysis.Matched = {
      def parts(p: Tree): List[(pattern: Tree, cases: List[Case])] = p match {
        case Wildcard()                                   => List((p, wildcard))
        case Bind(_, inner)                               => parts(inner)
        case Alternatives(ps)                             => ps.flatMap(parts)
        case TypedOrTest(inner, tpt) if whole <:< tpt.tpe => parts(inner)
        case _                                            =>
          val cases = p match {
            case TypedOrTest(_, tpt)                                        => within(all, tpt.tpe)
            case Unapply(fun, _, _) if fun.symbol.flags.is(Flags.Synthetic) => all.filter(_.symbol == fun.symbol.owner.companionClass)
            case t: Term                                                    => casesFor(all, whole, t)
            case _                                                          => Nil
          }
          if (cases.isEmpty)
            report.errorAndAbort("Can't tell which cases this pattern matches: match a case by its constructor, its name or its type.", p.pos)
          List((p, cases))
      }
      val alternatives                                             = parts(p)
      val conditions                                               = for {
        (p, cases) <- alternatives
        c          <- all
        rs          = restrictions(p, c.tpe, Nil) if rs.isEmpty || cases.contains(c)
      } yield c.name -> rs
      MachineAnalysis.Matched(alternatives.flatMap(_.cases).map(_.name).distinct, conditions.groupMap(_._1)(_._2))
    }

    // What `p` requires of a value of type `t`, which is empty if it matches all of them. `path` has the fields that
    // lead to the value. An extractor that the user wrote may reject any value.
    private def restrictions(p: Tree, t: TypeRepr, path: List[String]): List[String] = p match {
      case Wildcard()                                                                                                                 => Nil
      case Bind(_, inner)                                                                                                             => restrictions(inner, t, path)
      case NamedArg(_, inner)                                                                                                         => restrictions(inner, t, path)
      case Alternatives(ps) if ps.exists(restrictions(_, t, path).isEmpty)                                                            => Nil
      // A type test on a generic type only checks the class, except that of an array.
      case TypedOrTest(inner, tpt)
          if t <:< tpt.tpe || (tpt.tpe.typeArgs.nonEmpty && !(tpt.tpe <:< TypeRepr.of[Array[?]]) && t.derivesFrom(tpt.tpe.typeSymbol)) =>
        restrictions(inner, t, path)
      case TypedOrTest(Wildcard(), tpt) if path.nonEmpty                                                                              => List(s"${path.mkString(".")}: ${oneLine(tpt)}")
      // One pattern can match all the fields of a case class compiled by Scala 2, and a case class can have more selectors
      // than fields, such as its own _2.
      case Unapply(CaseClass(product), _, ps) if t.derivesFrom(product.typeSymbol) && ps.sizeIs == product.typeSymbol.caseFields.size =>
        ps.zip(product.typeSymbol.caseFields).flatMap((p, f) => restrictions(p, product.memberType(f), path :+ f.name))
      case value: Term if t.isSingleton && value.tpe <:< t                                                                            => Nil
      case _                                                                                                                          =>
        // The position of a literal includes the name of its field, as in `slices = 8`.
        List(path.lastOption.fold(oneLine(p))(f => s"${path.mkString(".")} = ${oneLine(p).replaceFirst(s"^`?\\Q$f\\E`?\\s*=\\s*", "")}"))
    }

    // The case class whose own unapply this is. It is the type of the parameter, because an unapply compiled by Scala 2
    // returns an Option. An unapplySeq isn't included, since its patterns may fix the number of values.
    private object CaseClass {
      def unapply(fun: Term): Option[TypeRepr] = fun.tpe.widen match {
        case MethodType(_, List(product), _) if fun.symbol.flags.is(Flags.Synthetic) && fun.symbol.name == "unapply" => Some(product)
        case _                                                                                                       => None
      }
    }

    // Messages show types without the annotations of capture checking.
    private def show(t: TypeRepr): String = t.dealias.show(using Printer.TypeReprShortCode)

    private def oneLine(t: Tree): String = t.pos.sourceCode.getOrElse(t.show).replaceAll("\\s*\n\\s*", " ")

    private def start(initial: Expr[S]): Case = leaves(initial.asTerm).flatMap(targets).distinct match {
      case List(c) => c
      case _       => report.errorAndAbort("The initial state must be one case.", initial.asTerm.pos)
    }

    // The compiler keeps one error where spans overlap. The problems of the graph go at the start of the call, so that
    // they don't hide the errors inside it.
    private def reportProblems(d: MachineAnalysis[Position]): Unit = {
      val call               = Position.ofMacroExpansion
      def place(p: Position) = s"${p.sourceFile.name}:${p.startLine + 1}"
      val graph              = states
        .filterNot(s => d.reach(s.name))
        .map(s => s"${s.name} can't be reached from the initial state." + s.symbol.pos.fold("")(at => s" (${place(at)})"))
      if (graph.nonEmpty) {
        val declaring = Iterator.iterate(Symbol.spliceOwner)(_.owner).takeWhile(!_.isNoSymbol).find(_.isClassDef)
        val name      = declaring.fold("?")(_.name.stripSuffix("$"))
        report.error(graph.mkString(s"The graph of $name has problems:\n  - ", "\n  - ", ""), Position(call.sourceFile, call.start, call.start))
      }
      d.problems.foreach(p => report.error(p.message(place), p.at))
    }

    private def name[T: Type](value: Expr[T], cases: List[Case]): Expr[String] = {
      val named = cases.map(c => CaseDef(MachineCodegen.pattern(c.tpe.asType), None, Expr(c.name).asTerm))
      Match(value.asTerm, named :+ CaseDef(Wildcard(), None, '{ "?" }.asTerm)).asExprOf[String]
    }

    // Whether `symbol` is the `state` that a transition returns to stay in its state.
    private def isCurrent(symbol: Symbol): Boolean = symbol.name == "state" && symbol.owner == TypeRepr.of[Decider].typeSymbol

    def states[Ev: Type, Ctx: Type, Id: Type](
      initial: Expr[S],
      cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]]
    ): Expr[Machine[S, C, E, Ev, Ctx, Id]] = {
      val (capabilities, current, outers) = transitions(cases.asTerm)
      // Guards and patterns run before a transition is chosen, so they can't reject.
      val effects                         = Set(capabilities.writer, capabilities.deadlines)
      for {
        cd           <- outers.map(_.state) ++ outers.flatMap(_.commands)
        (part, tree) <- cd.guard.map(("A guard", _)).toList :+ ("A pattern", cd.pattern)
        if rejections(tree).nonEmpty || trees(tree).exists(t => effects.contains(t.symbol))
      } report.error(
        s"$part can't reject the command, emit an event, schedule a command or run a transition, since it only decides whether the case applies: do it in the transition.",
        tree.pos
      )
      val analysis                        = MachineAnalysis(
        states.map(_.name),
        start(initial).name,
        outers.map { (oc, _, _, ics) =>
          val names          = current :: List(oc.pattern).collect { case b: Bind => b.symbol }
          def stays(t: Term) = names.contains(peel(t).symbol) || isCurrent(peel(t).symbol)
          // A wildcard names every command, but no state, since a state that no case names is final.
          MachineAnalysis.Outer(
            oc.pos,
            matchesOf(states, TypeRepr.of[S], Nil)(oc.pattern),
            oc.guard.map(oneLine),
            ics.map { ic =>
              val (stay, go) = leaves(ic.rhs).partition(l => stays(l.term))
              MachineAnalysis.Inner(
                ic.pos,
                matchesOf(commands, TypeRepr.of[C], commands)(ic.pattern),
                ic.guard.map(oneLine),
                go.flatMap(targets).map(c => Some(c.name)) ++ stay.map(_ => None),
                rejections(ic.rhs)
              )
            }
          )
        }
      )
      reportProblems(analysis)
      val finals                          = analysis.graph.finalStates.flatMap(name => states.find(_.name == name)).map(_.tpe.asType)
      // The decision is a method, because the capture checker doesn't check the body of a lambda that a macro generates.
      '{
        def decide(
          reader: StateReader[S],
          command: C,
          abort: Abort[E],
          call: purelogic.Reader[Call[Ctx, Id]],
          events: Writer[Ev],
          deadlines: Writer[Deadline[C]]
        ): Option[S] = {
          val state = reader.get
          ${
            MachineCodegen.decide[S, C, E, Ev, Ctx, Id](
              cases,
              finals,
              'state,
              'command,
              (reader = 'reader, abort = 'abort, call = 'call, writer = 'events, deadlines = 'deadlines)
            )
          }
        }
        new Machine[S, C, E, Ev, Ctx, Id](
          ${ Expr(analysis.graph) },
          $initial,
          decide,
          (s: S) => ${ name('s, states) },
          (c: C) => ${ name('c, commands) }
        )
      }
    }
  }

  given ToExpr[Graph.Transition] with {
    def apply(t: Graph.Transition)(using Quotes): Expr[Graph.Transition] =
      '{ Graph.Transition(${ Expr(t.from) }, ${ Expr(t.command) }, ${ Expr(t.to) }, ${ Expr(t.rejections) }, ${ Expr(t.conditions) }) }
  }

  given ToExpr[Graph] with {
    def apply(g: Graph)(using Quotes): Expr[Graph] =
      '{ Graph(${ Expr(g.initial) }, ${ Expr(g.states) }, ${ Expr.ofList(g.transitions.grouped(50).map(part).toList) }.flatten) }

    // A large graph doesn't fit in one method of the JVM, so each part of it has its own.
    private def part(transitions: List[Graph.Transition])(using Quotes): Expr[List[Graph.Transition]] = '{
      def part: List[Graph.Transition] = ${ Expr(transitions) }
      part
    }
  }
}
