package util

class GreetingSuite extends munit.FunSuite {
  test("greeting") {
    assertEquals(Greeting.hello("IDEA"), "Hello, IDEA")
  }
}
