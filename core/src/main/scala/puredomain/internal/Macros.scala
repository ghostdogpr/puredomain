package puredomain.internal

import scala.quoted.*

import puredomain.*

// This object is public because a package-private macro implementation makes the compiler warn "mocking up superclass".
object Macros {

  def states[S: Type, C: Type, E: Type, Ev: Type, Ctx: Type, Id: Type](
    initial: Expr[S],
    cases: Expr[Transitions[S, C, E, Ev, Ctx, Id]]
  )(using Quotes): Expr[Machine[S, C, E, Ev, Ctx, Id]] = new MachineReader.Reader[S, C, E]().states(initial, cases)

  def lists[G: Type, D: Type](using Quotes): Expr[Model.Lists[G, D]] = {
    import quotes.reflect.*
    if (Expr.summon[D <:< G].isEmpty) {
      report.errorAndAbort(s"${nameOf(TypeRepr.of[D])} isn't listed by the model of this runtime. Add it to the model.")
    }
    '{ new Model.Lists[G, D]() }
  }

  def reads[C: Type, X: Type](using Quotes): Expr[Model.Reads[C, X]] = {
    import quotes.reflect.*
    def isNone(t: TypeRepr): Boolean = t =:= TypeRepr.of[Unit]
    def name(t: TypeRepr): String    = Members.article(t.dealias.widen.show(using Printer.TypeReprShortCode))
    Expr.summon[X <:< C] match {
      case Some(context) => '{ new Model.Reads[C, X]($context) }
      case None          =>
        val (read, sent) = (TypeRepr.of[C], TypeRepr.of[X])
        report.errorAndAbort(
          if (isNone(read)) "The aggregate or state machine reads no context, so send this without one."
          else if (isNone(sent)) s"The aggregate or state machine reads ${name(read)} as its context, so send this with one."
          else s"The aggregate or state machine reads ${name(read)} as its context, and this is ${name(sent)}."
        )
    }
  }

  def declared(using Quotes): Expr[StateIndex.Declared] = {
    import quotes.reflect.*
    // Skipping a lambda would mistake its enclosing val for the owner of queryAllBy.
    val owner = Iterator.iterate(Symbol.spliceOwner)(_.owner).dropWhile(one => one.flags.is(Flags.Synthetic) && !one.isDefDef).next()
    val part  = owner.owner
    val isIn  = part.isClassDef && part.typeRef.derivesFrom(TypeRepr.of[StateKeeper].typeSymbol)
    if (!owner.isValDef || !isIn || owner.flags.is(Flags.Private) || owner.flags.is(Flags.Protected))
      report.errorAndAbort("queryAllBy is stored under the name of its val, so declare it as a public val of the aggregate.")
    '{ new StateIndex.Declared() }
  }

  def names[C: Type](using Quotes): Expr[Policy.Names[C]] = {
    import quotes.reflect.*
    val name = nameOf(TypeRepr.of[C])
    Type.of[C] match {
      case '[Capability[t]] if TypeRepr.of[t].dealias.typeArgs.nonEmpty =>
        report.errorAndAbort(
          s"The capability ${TypeRepr.of[t].dealias.show(using Printer.TypeReprShortCode)} has type arguments, but a runtime finds a capability by its class alone. Declare its trait without type parameters."
        )
      case _                                                            => ()
    }
    Expr.summon[Policy.Job[C]] match {
      case Some(job) => '{ new Policy.Names[C]($job) }
      case None      =>
        report.errorAndAbort(
          if (TypeRepr.of[C] <:< TypeRepr.of[Handler])
            s"This policy sends a command to $name, so name it in its header, as in Policy($name)."
          else s"$name can only be used in the cases of a policy that names it in its header, as in Policy($name)."
        )
    }
  }

  def unlisted[E: Type](declaration: String)(using Quotes): Expr[Nothing] = {
    import quotes.reflect.*
    val rejections = Members.union(TypeRepr.of[E]).map(Members.nameOfRejection)
    report.errorAndAbort(
      s"This rejects with ${rejections.mkString(" | ")}, so add it to $declaration, or to the type of the method that calls this."
    )
  }

  // Only an object can't declare the type later, so any other state machine keeps its abstract `Error`.
  def rejections[E: Type](using Quotes): Expr[StateMachine.Rejections[E, ?]] = {
    import quotes.reflect.*
    val errorMember = TypeRepr.of[StateMachine[?, ?]].typeSymbol.typeMember("Error")
    TypeRepr.of[E].dealias match {
      case error @ TypeRef(owner, _) if error.typeSymbol == errorMember && owner.typeSymbol.flags.is(Flags.Module) =>
        // Never called, since an `E` that isn't declared has no value.
        '{ new StateMachine.Rejections[E, Nothing]([N] => (_, notAllowed) => notAllowed) }
      case _                                                                                                       =>
        '{ new StateMachine.Rejections[E, E]([N] => (error, _) => error) }
    }
  }

  private def nameOf(using q: Quotes)(member: q.reflect.TypeRepr): String =
    Members.union(member).map(one => if (one.termSymbol.exists) one.termSymbol.name else one.typeSymbol.name).mkString(", ")
}
