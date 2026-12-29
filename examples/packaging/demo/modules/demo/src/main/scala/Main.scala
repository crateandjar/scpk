package demo

import scala.jdk.CollectionConverters.*
import scala.util.Using

object Main:
  def main(args: Array[String]): Unit =
    val resources = getClass.getClassLoader.getResources("provider.txt")
    for url <- resources.asScala do
      println(Using.resource(scala.io.Source.fromURL(url))(_.mkString.trim))
    println(sys.props("demo.greeting"))
    println(sys.props("demo.count"))
    args.foreach(arg => println(s"[$arg]"))
