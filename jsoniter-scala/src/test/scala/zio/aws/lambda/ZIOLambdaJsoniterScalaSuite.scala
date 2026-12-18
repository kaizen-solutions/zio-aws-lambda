package zio.aws.lambda

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReaderException, JsonValueCodec}
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import zio.{ZIO, ZLayer}
import zio.test.*

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8

object ZIOLambdaJsoniterScalaSuite extends ZIOSpecDefault:
  import LambdaTestSupport.*

  final case class Greeting(name: String)
  final case class Response(message: String, requestId: String)

  given JsonValueCodec[Greeting] = JsonCodecMaker.make
  given JsonValueCodec[Response] = JsonCodecMaker.make

  class GreetingLambda extends ZIOLambdaJsoniterScala[Greeting, Response]:
    type R = Unit
    override def layer = ZLayer.succeed(())

    override def apply(event: Greeting, context: Context) =
      ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))

  override def spec = suite("ZIOLambdaJsoniterScala")(
    test("AWS can instantiate the handler and derived codecs handle UTF-8") {
      val lambda   = classOf[GreetingLambda].getConstructor().newInstance()
      val response = invokeLambda(lambda, """{"name":"Zoë 🌍"}""")
      assertTrue(response == """{"message":"Hello, Zoë 🌍","requestId":"req-1"}""")
    },
    test("streams large events, flushes the response and leaves AWS streams open") {
      val name  = "abc" * 100000
      val input = new ByteArrayInputStream(s"""{"name":"$name"}""".getBytes(UTF_8)):
        override def close(): Unit = throw new AssertionError("closed input")
      var flushed = false
      val output  = new ByteArrayOutputStream():
        override def flush(): Unit = flushed = true
        override def close(): Unit = throw new AssertionError("closed output")

      new GreetingLambda().handleRequest(input, output, new TestContext)
      assertTrue(
        flushed,
        output.toString(UTF_8) == s"""{"message":"Hello, $name","requestId":"req-1"}"""
      )
    },
    test("rejects malformed, mistyped and trailing JSON without dumping the payload") {
      val lambda = new GreetingLambda()
      ZIO
        .foreach(List("{", """{"name":1}""", """{"name":"private"} {}""")) { input =>
          ZIO.attempt(invokeLambda(lambda, input)).flip
        }
        .map { errors =>
          assertTrue(
            errors.forall(_.isInstanceOf[JsonReaderException]),
            errors.forall(error => !error.getMessage.contains("private"))
          )
        }
    },
    test("a readerConfig override applies only to that handler") {
      val lambda = new GreetingLambda:
        override protected val readerConfig = super.readerConfig.withCheckForEndOfInput(false)

      val input    = """{"name":"Ada"} {}"""
      val response = invokeLambda(lambda, input)
      assertTrue(response == """{"message":"Hello, Ada","requestId":"req-1"}""") &&
      assert(invokeLambda(new GreetingLambda(), input))(Assertion.throwsA[JsonReaderException])
    },
    test("None and handler failures leave the response empty") {
      val lambda = new ZIOLambdaJsoniterScala[Greeting, Response]:
        type R = Unit
        override def layer                                    = ZLayer.succeed(())
        override def apply(event: Greeting, context: Context) =
          if event.name.isEmpty then ZIO.fail(new IllegalArgumentException("empty name"))
          else ZIO.none

      val output = new ByteArrayOutputStream()
      for
        error  <- ZIO.attempt(invokeLambda(lambda, """{"name":""}""", output = output)).flip
        result <- ZIO.attempt(invokeLambda(lambda, """{"name":"Ada"}""", output = output))
      yield assertTrue(error.getMessage == "empty name", result.isEmpty)
    },
    test("propagates output failures") {
      val failure = new IOException("flush failed")
      val output  = new ByteArrayOutputStream():
        override def flush(): Unit = throw failure
      ZIO
        .attempt(invokeLambda(new GreetingLambda(), """{"name":"Ada"}""", output = output))
        .flip
        .map(error => assertTrue(error == failure))
    }
  ) @@ TestAspect.blocking
end ZIOLambdaJsoniterScalaSuite
