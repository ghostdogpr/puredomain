//> using scala 3.10.1
//> using options -no-indent -Werror
//> using dep com.kubuszok::scala-cli-md-spec:0.3.0

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.kubuszok.scalaclimdspec.testSnippets

// Scala CLI compiles the named blocks on each page together. Other blocks must match those examples or the shop
// unless marked `ignore`.
@main def check(version: String): Unit = {
  val pages  = (Path.of("README.md") :: list("docs", ".md")).map(Page.read)
  val shop   = list("examples/shop/domain/src/main/scala/shop", ".scala").map(path => Page.lines(Files.readString(path)))
  val files  = shop ++ pages.flatMap(_.files)
  val errors = pages.flatMap(_.errors(files))
  errors.foreach(println)
  if (errors.nonEmpty) sys.exit(1)

  val examples = Files.createTempDirectory("puredomain-docs")
  pages.foreach(page => Files.writeString(examples.resolve(page.name), page.example.replace("@VERSION@", version)))
  testSnippets(Array(examples.toString))()
}

def list(directory: String, extension: String): List[Path] =
  Using.resource(Files.list(Path.of(directory)))(_.iterator.asScala.filter(_.toString.endsWith(extension)).toList.sorted)

enum Block {
  case File(name: String, code: String)
  case Excerpt(line: Int, code: String)
}

case class Page(name: String, blocks: List[Block]) {
  def example: String =
    blocks.collect { case Block.File(file, code) => s"```scala\n// file: $file - part of $name\n$code```\n" }.mkString("\n")

  def files: List[List[String]] = blocks.collect { case Block.File(_, code) => Page.lines(code) }

  // The paragraphs of an excerpt can be apart in the example, so each one is looked up on its own.
  def errors(files: List[List[String]]): List[String] =
    for {
      case Block.Excerpt(line, code) <- blocks
      paragraph <- code.split("\n\\s*\n").toList.map(Page.lines)
      if !files.exists(_.containsSlice(paragraph))
    } yield s"$name:$line: this code isn't in the example of a page or in the shop:\n${paragraph.mkString("\n")}\n"
}

object Page {
  private val block = """(?ms)^```scala([^\n]*)\n(.*?)^```$""".r
  private val file  = """.*\[(.+\.scala)\]""".r

  def read(path: Path): Page = {
    val text   = Files.readString(path)
    val blocks = block.findAllMatchIn(text).toList.flatMap { found =>
      (found.group(1), found.group(2)) match {
        case (file(name), code)                   => Some(Block.File(name, code))
        case (info, _) if info.contains("ignore") => None
        case (_, code)                            => Some(Block.Excerpt(text.take(found.start).count(_ == '\n') + 1, code))
      }
    }
    Page(path.getFileName.toString, blocks)
  }

  def lines(code: String): List[String] =
    code.linesIterator.map(_.trim).filter(line => line.nonEmpty && (!line.startsWith("//") || line.startsWith("//>"))).toList
}
