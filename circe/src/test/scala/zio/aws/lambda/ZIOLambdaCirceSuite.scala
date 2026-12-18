package zio.aws.lambda

import io.circe.*
import zio.{ZIO, ZLayer}
import zio.test.*
import zio.test.Assertion.{containsString, hasMessage, isSubtype, throws, throwsA}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger

final case class Greeting(name: String) derives Decoder
final case class Response(message: String, requestId: String) derives Encoder.AsObject

final class GreetingLambda extends ZIOLambdaCirce[Greeting, Response]:
  type R = Unit

  override def layer = ZLayer.succeed(())

  override def apply(event: Greeting, context: Context) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))

object ZIOLambdaCirceSuite extends ZIOSpecDefault:
  import LambdaTestSupport.*

  override def spec = suite("ZIOLambdaCirce")(
    test(
      "AWS can instantiate the handler and the derived codecs handle UTF-8 events and results"
    ) {
      val lambda   = classOf[GreetingLambda].getConstructor().newInstance()
      val response = invokeLambda(lambda, """{"name":"Zoë 🌍"}""")
      assertTrue(response == """{"message":"Hello, Zoë 🌍","requestId":"req-1"}""")
    },
    test(
      "Circe JSON round-trips nulls, large integers and high-precision decimals"
    ) {
      val lambda = new ZIOLambdaCirce[Json, Json]:
        type R = Unit
        override def layer                                = ZLayer.succeed(())
        override def apply(event: Json, context: Context) = ZIO.some(event)

      val json =
        """{"values":[null,9223372036854775808,1.23456789012345678901234567890123456789]}"""
      assertTrue(invokeLambda(lambda, json) == json, invokeLambda(lambda, "null") == "null")
    },
    test(
      "streams a large event, flushes the response and leaves both AWS streams open"
    ) {
      val name  = "abc" * 100000
      val input =
        new ByteArrayInputStream(s"""{"name":"$name"}""".getBytes(UTF_8)):
          override def close(): Unit = throw new AssertionError("closed input")

      var flushed = false

      val output = new ByteArrayOutputStream():
        override def flush(): Unit = flushed = true
        override def close(): Unit = throw new AssertionError("closed output")

      new GreetingLambda()
        .handleRequest(input, output, new TestContext)

      assertTrue(
        flushed,
        output.toString(UTF_8) == s"""{"message":"Hello, $name","requestId":"req-1"}"""
      )
    },
    test(
      "malformed JSON and invalid event fields are rejected before the handler runs"
    ) {
      val lambda = new GreetingLambda()
      assert(invokeLambda(lambda, "{"))(throwsA[ParsingFailure]) &&
      assert(invokeLambda(lambda, """{"name":1}"""))(
        throws(isSubtype[DecodingFailure](hasMessage(containsString("name"))))
      )
    },
    test(
      "trailing JSON fails without dumping the request in the error message"
    ) {
      ZIO.attempt(invokeLambda(new GreetingLambda(), """{"name":"private"} {}""")).flip.map {
        error =>
          assertTrue(error.isInstanceOf[ParsingFailure], !error.getMessage.contains("private"))
      }
    },
    test(
      "failure and None both finalize request resources and leave the handler usable"
    ) {
      val finalized = new AtomicInteger()
      val lambda    = new ZIOLambdaCirce[Boolean, Json]:
        type R = Unit
        override def layer                                   = ZLayer.succeed(())
        override def apply(event: Boolean, context: Context) =
          ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit) *>
            (if event then ZIO.fail(new IllegalArgumentException("bad event"))
             else ZIO.none)

      for
        failure <- ZIO.attempt(invokeLambda(lambda, "true")).flip
        afterFailure = finalized.get()
        response <- ZIO.attempt(invokeLambda(lambda, "false"))
      yield assertTrue(
        failure.isInstanceOf[IllegalArgumentException],
        failure.getMessage == "bad event",
        afterFailure == 1,
        response == "",
        finalized.get() == 2
      )
    },
    test("custom client data retains valid JSON and ignores malformed values") {
      val mobile = ClientContext(
        ClientContextClient("installation", "app", "version", "code", "package"),
        ClientContextEnv("17", "ios", "make", "model", "fr"),
        Map("key" -> "[1,true]", "bad" -> "{")
      )
      assertTrue(mobile.custom.toJson.noSpaces == """{"key":[1,true]}""")
    }
  ) @@ TestAspect.blocking
end ZIOLambdaCirceSuite
