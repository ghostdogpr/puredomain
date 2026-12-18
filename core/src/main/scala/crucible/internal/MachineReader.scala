package crucible.internal

import scala.quoted.*

import purelogic.{Abort, StateReader, Writer}

import crucible.*
import crucible.internal.TransitionTrees.{peel, transitions}

/**
  * Checks a state machine's states, commands, errors and transitions, and returns the code that builds its `Machine`.
  * Every problem it finds becomes a compile error at the user's line, including those that [[MachineAnalysis]] finds.
  * [[MachineCodegen]] generates the decision itself.
  */
private[crucible] object MachineReader {

  private enum Family(val label: String) {
    case States   extends Family("states")
    case Commands extends Family("commands")
    case Errors   extends Family("errors")

    // States and commands are told apart by their type, so their cases must be disjoint. Errors only label the graph.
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

    // The type of `symbol` from where the state machine reaches `parent`, through the objects that hold the symbol. The
    // symbol's own type is the one seen inside these objects, which the generated code is outside of.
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
          s"${symbol.name} must be an enum, a sealed trait or a sealed abstract class, so that its ${family.label} are known.",
          position(symbol)
        )
      // A case under two sealed groups is reached twice.
      val cases                              = leaves(symbol).distinctBy(_.symbol)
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

    private val declaring: Option[Symbol] =
      Iterator.iterate(Symbol.spliceOwner)(_.owner).takeWhile(!_.isNoSymbol).find(_.flags.is(Flags.Module))

    private val states: List[Case]   = distinctCases(casesOf(TypeRepr.of[S], Family.States), Family.States)
    private val commands: List[Case] = distinctCases(casesOf(TypeRepr.of[C], Family.Commands), Family.Commands)
    private val errors: List[Case]   = distinctCases(errorsOf(TypeRepr.of[E]), Family.Errors)

    private def errorsOf(t: TypeRepr): List[Case] = union(t).flatMap {
      case d: TermRef                    => List(Case(d.termSymbol, d))
      case d if isGrouping(d.typeSymbol) => casesOf(d, Family.Errors)
      case d                             => List(Case(d.typeSymbol, d))
    }

    private def union(t: TypeRepr): List[TypeRepr] = t.dealias match {
      case OrType(a, b)                    => union(a) ++ union(b)
      case d if d =:= TypeRepr.of[Nothing] => Nil
      case d                               => List(d)
    }

    private def within(all: List[Case], t: TypeRepr): List[Case] =
      union(t).flatMap(d => all.filter(c => c.tpe <:< d || d <:< c.tpe || applies(c, d))).distinct

    // An enum's singleton case also has the enum's type, so only an applied type counts as a generic group.
    private def applies(c: Case, d: TypeRepr): Boolean = d match {
      case _: AppliedType => c.tpe.derivesFrom(d.typeSymbol) && d <:< c.tpe.baseType(d.typeSymbol)
      case _              => false
    }

    private def narrowedCases(all: List[Case], whole: TypeRepr, t: TypeRepr): List[Case] = if (whole <:< t) Nil else within(all, t)

    // A rejection that no case matches keeps its type as a label, so that the graph never hides it.
    private def labels(t: TypeRepr): List[String] = union(t).flatMap { d =>
      within(errors, d) match {
        case Nil if d <:< TypeRepr.of[E] => List(d.show(using Printer.TypeReprShortCode))
        case cases                       => cases.map(_.name)
      }
    }.distinct

    private def constructedClass(t: Term): Option[Symbol] = peel(t) match {
      case Inlined(_, _, body)                                                                                 => constructedClass(body)
      case Apply(fn, _)                                                                                        => constructedClass(fn)
      case TypeApply(fn, _)                                                                                    => constructedClass(fn)
      case Select(New(tpt), _)                                                                                 => Some(tpt.tpe.typeSymbol)
      case s @ Select(ref, "apply") if ref.symbol.flags.is(Flags.Module) && s.symbol.flags.is(Flags.Synthetic) => Some(ref.symbol.companionClass)
      case r @ (Ident(_) | Select(_, _)) if r.symbol.isTerm && !r.symbol.isDefDef                              => Some(r.symbol)
      case _                                                                                                   => None
    }

    private def caseFor(all: List[Case], t: Term): Option[Case] =
      constructedClass(t).flatMap(s => all.find(_.symbol == s)).orElse(singleton(all, t.tpe))

    private def singleton(all: List[Case], t: TypeRepr): Option[Case] = t.widenByName match {
      case r: TermRef => all.find(_.symbol == r.termSymbol).orElse(singleton(all, r.qualifier.memberType(r.termSymbol)))
      case _          => None
    }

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

    private def targets(leaf: Leaf): List[Case] = caseFor(states, leaf.term).fold {
      val tpe = leaf.term.tpe.widen
      narrowedCases(states, TypeRepr.of[S], tpe) match {
        case Nil   =>
          report.errorAndAbort(
            s"Can't tell which state this is from its type, ${show(tpe)}: build a case of ${TypeRepr.of[S].dealias.typeSymbol.name} here or ascribe it a case or a union of cases. To stay in the state, bind it in the outer case, as in case s @ Placed(_), and return s.",
            leaf.at
          )
        case cases => cases
      }
    }(List(_))

    // Inlining binds arguments to proxies, vals or defs for by-name ones, so they are followed back to the argument.
    private def rejections(body: Term): List[String] = {
      val abort                            = TypeRepr.of[Abort[?]].typeSymbol
      val either                           = TypeRepr.of[Either[?, ?]].typeSymbol
      val methods                          = Set("fail", "ensure", "ensureNot", "extractOption", "extractEither")
      val nodes                            = trees(body)
      val proxies                          = nodes.collect {
        case v @ ValDef(_, _, Some(rhs))      => v.symbol -> rhs
        case d @ DefDef(_, Nil, _, Some(rhs)) => d.symbol -> rhs
      }.toMap
      def resolve(t: Term): Term           = peel(t) match {
        case ref: Ident => proxies.get(ref.symbol).fold(ref)(resolve)
        case other      => other
      }
      def abortsOf(fn: Term): List[String] = fn.tpe.widen match {
        case MethodType(_, params, _) =>
          params
            .map(_.widenByName.dealias)
            .collect { case AppliedType(tycon, List(x)) if tycon.typeSymbol == abort => labels(x) }
            .flatten
        case _                        => Nil
      }
      nodes.flatMap {
        case Apply(fn, _ :+ last) if methods(fn.symbol.name) && fn.symbol.owner == abort =>
          val error = resolve(last)
          if (fn.symbol.name == "extractEither") error.tpe.widen.baseType(either) match {
            case AppliedType(_, List(left, _)) => labels(left)
            case _                             => Nil
          }
          else caseFor(errors, error).fold(labels(error.tpe.widen))(c => List(c.name))
        case Apply(fn, _)                                                                => abortsOf(fn)
        case _                                                                           => Nil
      }.distinct
    }

    private def trees(t: Tree): List[Tree] = new TreeAccumulator[List[Tree]] {
      def foldTree(acc: List[Tree], tree: Tree)(owner: Symbol): List[Tree] = foldOverTree(tree :: acc, tree)(owner)
    }.foldTree(Nil, t)(Symbol.spliceOwner).reverse

    private def matchesOf(all: List[Case], whole: TypeRepr, wildcard: List[Case])(p: Tree): MachineAnalysis.Matched = {
      def some(cases: List[Case], p: Tree)                         =
        if (cases.isEmpty)
          report.errorAndAbort("Can't tell which cases this pattern matches: match a case by its constructor, its name or its type.", p.pos)
        else cases.map(_.name)
      def leaf(p: Tree, names: List[String], covers: List[String]) =
        MachineAnalysis.Matched(names, covers, names.filterNot(covers.contains).map(n => (name = n, pattern = oneLine(p))))
      def loop(p: Tree): MachineAnalysis.Matched                   = p match {
        case Wildcard()                                   => MachineAnalysis.Matched(wildcard.map(_.name), all.map(_.name), Nil)
        case Bind(_, inner)                               => loop(inner)
        case Alternatives(ps)                             =>
          val each   = ps.map(loop)
          val covers = each.flatMap(_.covers).distinct
          MachineAnalysis.Matched(each.flatMap(_.names).distinct, covers, each.flatMap(_.restricted).filterNot(r => covers.contains(r.name)))
        case TypedOrTest(inner, tpt) if whole <:< tpt.tpe => loop(inner)
        case TypedOrTest(inner, tpt)                      =>
          val names = some(within(all, tpt.tpe), p)
          // A user's extractor may reject any value, so it covers no case.
          inner match {
            case Unapply(fun, _, _) if !fun.symbol.flags.is(Flags.Synthetic) => leaf(p, names, Nil)
            case _                                                           =>
              leaf(p, names, loop(inner).covers.intersect(all.filter(c => names.contains(c.name) && passes(c, tpt.tpe)).map(_.name)))
          }
        case Unapply(fun, _, ps)                          =>
          val names = some(if (fun.symbol.flags.is(Flags.Synthetic)) all.filter(_.symbol == fun.symbol.owner.companionClass) else Nil, p)
          leaf(p, names, if (product(fun).exists(anyFields(_, ps))) names else Nil)
        case t: Term                                      =>
          caseFor(all, t).fold(leaf(p, some(narrowedCases(all, whole, t.tpe.widen), p), Nil))(c => leaf(p, List(c.name), List(c.name)))
        case _                                            => leaf(p, some(Nil, p), Nil)
      }
      loop(p)
    }

    // The case class is read from the parameter, because an unapply compiled by Scala 2 returns an Option. An
    // unapplySeq is left out, since its patterns may fix the number of values.
    private def product(fun: Term): Option[TypeRepr] = fun.tpe.widen match {
      case MethodType(_, List(scrutinee), _) if fun.symbol.flags.is(Flags.Synthetic) && fun.symbol.name == "unapply" => Some(scrutinee)
      case _                                                                                                         => None
    }

    private def anyFields(product: TypeRepr, ps: List[Tree]): Boolean =
      ps.corresponds(product.typeSymbol.caseFields.map(product.memberType))(anyValue)

    // A type test on a generic type only checks the class.
    private def passes(c: Case, t: TypeRepr): Boolean = t match {
      case _: AppliedType => c.tpe.derivesFrom(t.typeSymbol)
      case _              => c.tpe <:< t
    }

    private def anyValue(p: Tree, field: TypeRepr): Boolean = p match {
      case Wildcard()              => true
      case Bind(_, inner)          => anyValue(inner, field)
      case Alternatives(ps)        => ps.exists(anyValue(_, field))
      case TypedOrTest(inner, tpt) => field <:< tpt.tpe && anyValue(inner, field)
      case Unapply(fun, _, ps)     =>
        product(fun).exists(c => field <:< c && anyFields(c, ps))
      case NamedArg(_, inner)      => anyValue(inner, field)
      case _                       => false
    }

    // Messages show types without the annotations of capture checking.
    private def show(t: TypeRepr): String = t.dealias match {
      case AnnotatedType(t, _) => show(t)
      case t                   => t.show(using Printer.TypeReprShortCode)
    }

    private def oneLine(t: Tree): String = t.pos.sourceCode.getOrElse(t.show).replaceAll("\\s*\n\\s*", " ")

    private def start(initial: Expr[S]): Case = targets((term = initial.asTerm, at = initial.asTerm.pos)) match {
      case List(c) => c
      case _       => report.errorAndAbort("The initial state must be one case.", initial.asTerm.pos)
    }

    // The compiler keeps one error where spans overlap. The graph's problems go at the start of the call, so that they
    // don't hide the errors inside it.
    private def reportProblems(d: MachineAnalysis[Position]): Unit = {
      val call               = Position.ofMacroExpansion
      def place(p: Position) = s"${p.sourceFile.name}:${p.startLine + 1}"
      val graph              = d.graph.problems.map(p => p.message + states.find(_.name == p.state).flatMap(_.symbol.pos).fold("")(at => s" (${place(at)})"))
      if (graph.nonEmpty)
        report.error(graph.mkString(s"The graph of ${d.name} has problems:\n  - ", "\n  - ", ""), Position(call.sourceFile, call.start, call.start))
      d.problems.foreach(p => report.error(p.message(place), p.at))
    }

    // The name of the case that `value` belongs to: the cases of states and of commands don't extend one another.
    private def name[T: Type](value: Expr[T], cases: List[Case]): Expr[String] = {
      val named = cases.map(c => CaseDef(MachineCodegen.pattern(c.tpe.asType), None, Expr(c.name).asTerm))
      Match(value.asTerm, named :+ CaseDef(Wildcard(), None, '{ "?" }.asTerm)).asExprOf[String]
    }

    private def reportDecidesOnly(part: String, at: Position): Unit = report.error(
      s"$part can't reject the command, emit an event, schedule a command or run a transition, since it only decides whether the case applies: do it in the transition.",
      at
    )

    private def casesOf(shared: Map[Symbol, List[CaseDef]])(t: Term): Either[Term, List[CaseDef]] = {
      def both(a: Term, b: Term) = casesOf(shared)(a).flatMap(first => casesOf(shared)(b).map(first ++ _))
      peel(t) match {
        case Apply(Select(a, "orElse"), List(b))               => both(a, b)
        case Apply(TypeApply(Select(a, "orElse"), _), List(b)) => both(a, b)
        case ref: Ident                                        => shared.get(ref.symbol).toRight(ref)
        case f @ Block(List(DefDef(_, List(TermParamClause(List(k))), _, Some(rhs))), Closure(_, _))
            if f.tpe <:< TypeRepr.of[PartialFunction[?, ?]] =>
          peel(rhs) match {
            case Match(x, cs) if peel(x).symbol == k.symbol => Right(cs)
            case other                                      => Left(other)
          }
        case other                                             => Left(other)
      }
    }

    def states[Ev: Type, Ctx: Type, Id: Type](
      initial: Expr[S],
      cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]]
    ): Expr[Machine[S, C, E, Ev, Ctx, Id]] = {
      val (capabilities, vals, outers) = transitions(cases.asTerm)
      // Vals and guards run before a transition is chosen, so vals can only share transitions and guards can't reject.
      val shared                       = vals.foldLeft(Map.empty[Symbol, List[CaseDef]]) { (shared, v) =>
        v.rhs.map(casesOf(shared)) match {
          case Some(Right(cs)) => shared + (v.symbol -> cs)
          case _               =>
            report.error(
              "A value declared before the cases can only share transitions, such as val cancel: PartialFunction[Command, State] = { case Cancel(reason) => Cancelled(reason) }. Compute other values in the transitions.",
              v.pos
            )
            shared
        }
      }
      val effects                      = shared.keySet + capabilities.writer + capabilities.deadlines
      def notCases(t: Term): Nothing   = report.errorAndAbort(
        t match {
          case _: Inlined =>
            "The commands of a state can't come from an inline method called with arguments. Share them with an outer case that names the states, such as case Draft(_) | Placed(_, _), or call a helper from a case in each state."
          case _: Match   =>
            "Write the commands of a state as a case block, such as { case Pay(amount) => ... }. A match on another value can't choose them, but a transition can match on it."
          case _          =>
            "The commands of a state are cases, possibly combined with orElse with a val declared first in the block given to states: { case Pay(amount) => ... }"
        },
        t.pos
      )
      val read                         = outers.map(oc => (oc, casesOf(shared)(oc.rhs).fold(notCases, identity)))
      val inners                       = read.flatMap(_._2).distinctBy(_.pos)
      (outers ++ inners).flatMap(_.guard).foreach { g =>
        if (rejections(g).nonEmpty || trees(g).exists(t => effects.contains(t.symbol))) reportDecidesOnly("A guard", g.pos)
      }
      // Patterns also run before a transition is chosen, so they can't use the Abort or a shared transition.
      val running                      = effects + capabilities.abort
      (outers ++ inners).flatMap(cd => trees(cd.pattern)).collect { case u: Unapply => u }.foreach { u =>
        if ((u.fun :: u.implicits).flatMap(trees).exists(t => running.contains(t.symbol))) reportDecidesOnly("A pattern", u.pos)
      }
      // The graph only sees a shared transition where it is the commands of a state.
      inners.flatMap(ic => trees(ic.rhs)).filter(t => shared.contains(t.symbol)).foreach { t =>
        report.error("A val that shares transitions can only be the commands of a state, alone or combined with orElse.", t.pos)
      }
      val analysis                     = MachineAnalysis(
        declaring.fold("?")(_.name.stripSuffix("$")),
        states.map(_.name),
        start(initial).name,
        read.map { (oc, ics) =>
          val bound          = Some(oc.pattern).collect { case b: Bind => b.symbol }
          def stays(t: Term) = bound.contains(peel(t).symbol)
          // A wildcard names no state, since unnamed states are final, and every command.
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
                go.flatMap(targets).map(_.name).distinct,
                stay.nonEmpty,
                rejections(ic.rhs)
              )
            }
          )
        }
      )
      reportProblems(analysis)
      val finals                       = states.filter(c => analysis.finalStates.contains(c.name)).map(_.tpe.asType)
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
      '{ Graph(${ Expr(g.name) }, ${ Expr(g.initial) }, ${ Expr(g.states) }, ${ Expr(g.transitions) }) }
  }
}
