package util

import cats.syntax.all._

object Greeting {
  def hello(name: String): String = List("Hello", name).mkString_(", ")
}
