package crucible.testkit.internal

import scala.deriving.Mirror
import scala.quoted.*

import crucible.internal.Members
import crucible.testkit.Sample

/**
  * Derives the samples of a type at the user's call: its given samples, those of an option or a list from its
  * elements', and those of an enum, a sealed trait or a case class from its cases' and fields'. A type it can't sample,
  * or a recursive one, is a compile error that names where it was found, such as Command.AddItem.sku.
  */
object Derivation {

  def sample[A: Type](using Quotes): Expr[Sample[A]] = {
    import quotes.reflect.*

    // A nested type is named with the types that enclose it, such as Order.Command.
    def name(s: Symbol): String =
      if (s.isNoSymbol || s.isPackageDef || s.owner.isPackageDef) s.name.stripSuffix("$")
      else s"${name(s.owner)}.${s.name.stripSuffix("$")}"

    def derive[T: Type](path: List[String], seen: List[TypeRepr]): Expr[Sample[T]] = {
      val t                                                                                            = TypeRepr.of[T].dealias
      def typeName                                                                                     = t.show(using Printer.TypeReprShortCode)
      val here                                                                                         = if (path.isEmpty) List(name(t.typeSymbol)) else path
      def none                                                                                         = {
        val where = if (path.isEmpty) "" else s" (at ${path.mkString(".")})"
        report.errorAndAbort(
          s"No samples of $typeName$where: derive them from an enum, a sealed trait or a case class, or give them with given Sample[$typeName] = Sample(...)."
        )
      }
      // The samples of each case or field of T that `isPart` keeps, named after it in the path.
      def parts(elems: TypeRepr, labels: TypeRepr)(isPart: TypeRepr => Boolean): List[Expr[Sample[?]]] =
        Members.elements(elems).zip(Members.elements(labels)).collect {
          case (e, ConstantType(StringConstant(label))) if isPart(e) =>
            e.asType match { case '[e] => derive[e](here :+ label, t :: seen) }
        }
      def each[E: Type](wrap: Expr[Sample[E]] => Expr[Sample[?]])                                      = wrap(derive[E](here, seen)).asExprOf[Sample[T]]
      Implicits.search(TypeRepr.of[Sample[T]]) match {
        case found: ImplicitSearchSuccess  => found.tree.asExprOf[Sample[T]]
        case ambiguous: AmbiguousImplicits => report.errorAndAbort(ambiguous.explanation)
        case _                             =>
          t match {
            case AppliedType(tycon, List(a)) if tycon.typeSymbol == TypeRepr.of[Option[Any]].typeSymbol =>
              a.asType match { case '[a] => each[a](s => '{ Sample.option[a]($s) }) }
            case AppliedType(tycon, List(a)) if tycon.typeSymbol == TypeRepr.of[List[Any]].typeSymbol   =>
              a.asType match { case '[a] => each[a](s => '{ Sample.list[a]($s) }) }
            case _ if seen.exists(_ =:= t)                                                              =>
              report.errorAndAbort(
                s"$typeName is recursive, so its samples can't be derived (at ${here.mkString(".")}): give them with given Sample[$typeName] = Sample(...)."
              )
            case _                                                                                      =>
              Expr.summon[Mirror.Of[T]] match {
                case Some('{ $m: Mirror.SumOf[T] { type MirroredElemTypes = elems; type MirroredElemLabels = labels } })     =>
                  // Of a generic type such as Phase[A], the type Phase[Draft] doesn't have the cases that extend Phase[Paid].
                  parts(TypeRepr.of[elems], TypeRepr.of[labels])(_ <:< t).map(_.asExprOf[Sample[? <: T]]) match {
                    case first :: more => '{ Sample.sum[T]($first, ${ Expr.ofList(more) }) }
                    case Nil           => none
                  }
                case Some('{ $m: Mirror.ProductOf[T] { type MirroredElemTypes = elems; type MirroredElemLabels = labels } }) =>
                  val all = Expr.ofList(parts(TypeRepr.of[elems], TypeRepr.of[labels])(_ => true))
                  '{ Sample.product[T]($all, (p: Product) => $m.fromProduct(p)) }
                case _                                                                                                       => none
              }
          }
      }
    }
    derive[A](Nil, Nil)
  }
}
