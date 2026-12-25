package puredomain.testkit.internal

import scala.collection.Factory
import scala.deriving.Mirror
import scala.quoted.*

import puredomain.internal.Members
import puredomain.testkit.Sample

// Derives the samples of a type where the user asks for them. An error names the path to the type that has none, such
// as Command.AddItem.sku.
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
      def parts(elems: TypeRepr, labels: TypeRepr)(isPart: TypeRepr => Boolean): List[Expr[Sample[?]]] =
        Members.elements(elems).zip(Members.elements(labels)).collect {
          case (e, ConstantType(StringConstant(label))) if isPart(e) =>
            e.asType match { case '[e] => derive[e](here :+ label, t :: seen) }
        }
      def each[E: Type](wrap: Expr[Sample[E]] => Expr[Sample[?]])                                      = wrap(derive[E](here, seen)).asExprOf[Sample[T]]
      def collection: Option[Expr[Sample[T]]]                                                          =
        t.baseType(TypeRepr.of[Iterable[Any]].typeSymbol).typeArgs.headOption.map(_.asType).flatMap {
          case '[e] =>
            Expr
              .summon[Factory[e, T]]
              .map(factory => each[e](s => '{ Sample.emptyOr[e, T]($s, $factory.fromSpecific(Nil))(e => $factory.fromSpecific(List(e))) }))
        }
      Implicits.search(TypeRepr.of[Sample[T]]) match {
        case found: ImplicitSearchSuccess  => found.tree.asExprOf[Sample[T]]
        case ambiguous: AmbiguousImplicits => report.errorAndAbort(ambiguous.explanation)
        case _                             =>
          t match {
            case AppliedType(tycon, List(a)) if tycon.typeSymbol == TypeRepr.of[Option[Any]].typeSymbol =>
              a.asType match { case '[a] => each[a](s => '{ Sample.emptyOr[a, Option[a]]($s, Option.empty[a])(Some(_)) }) }
            case _ if seen.exists(_ =:= t)                                                              =>
              report.errorAndAbort(
                s"$typeName is recursive, so its samples can't be derived (at ${here.mkString(".")}): give them with given Sample[$typeName] = Sample(...)."
              )
            case _                                                                                      =>
              collection.getOrElse(Expr.summon[Mirror.Of[T]] match {
                case Some('{ $m: Mirror.SumOf[T] { type MirroredElemTypes = elems; type MirroredElemLabels = labels } })     =>
                  // Phase[Draft] doesn't have the cases of Phase[A] that extend Phase[Paid].
                  parts(TypeRepr.of[elems], TypeRepr.of[labels])(_ <:< t).map(_.asExprOf[Sample[? <: T]]) match {
                    case first :: more => '{ Sample.sum[T]($first, ${ Expr.ofList(more) }) }
                    case Nil           => none
                  }
                case Some('{ $m: Mirror.ProductOf[T] { type MirroredElemTypes = elems; type MirroredElemLabels = labels } }) =>
                  val all = Expr.ofList(parts(TypeRepr.of[elems], TypeRepr.of[labels])(_ => true))
                  '{ Sample.product[T]($all, (p: Product) => $m.fromProduct(p)) }
                case _                                                                                                       => none
              })
          }
      }
    }
    derive[A](Nil, Nil)
  }
}
