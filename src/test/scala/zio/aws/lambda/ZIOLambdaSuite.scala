package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import io.circe.{Decoder, DecodingFailure, Encoder, Json, ParsingFailure}
import munit.FunSuite
import zio.{Duration, FiberFailure, Scope, ZIO, ZLayer}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeoutException

final case class Greeting(name: String) derives Decoder
final case class Response(message: String, requestId: String) derives Encoder.AsObject

final class GreetingLambda extends ZIOLambda.Simple[Greeting, Response]:
  type R = Unit

  override def layer                                             = ZLayer.succeed(())
  override def apply(event: Greeting, context: Context, init: R) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))

class ZIOLambdaSuite extends FunSuite:
  private class TestContext extends aws.Context:
    override def getAwsRequestId()                     = "req-1"
    override def getLogGroupName()                     = "group"
    override def getLogStreamName()                    = "stream"
    override def getFunctionName()                     = "function"
    override def getFunctionVersion()                  = "42"
    override def getInvokedFunctionArn()               = "arn"
    override def getMemoryLimitInMB()                  = 512
    override def getIdentity(): aws.CognitoIdentity    = null
    override def getClientContext(): aws.ClientContext = null
    override def getRemainingTimeInMillis()            = 10000
    override def getLogger(): aws.LambdaLogger         = null

  private def invoke(
      lambda: aws.RequestStreamHandler,
      json: String,
      context: aws.Context = new TestContext,
      output: ByteArrayOutputStream = new ByteArrayOutputStream()
  ): String =
    lambda.handleRequest(
      new ByteArrayInputStream(json.getBytes(UTF_8)),
      output,
      context
    )
    output.toString(UTF_8)

  private def withStderr[A](body: => A): (A, String) =
    val buffer   = new ByteArrayOutputStream()
    val original = System.err
    System.setErr(new PrintStream(buffer, true, UTF_8))
    try (body, buffer.toString(UTF_8))
    finally System.setErr(original)

  test(
    "AWS can instantiate the handler and the derived codecs handle UTF-8 events and results"
  ) {
    val lambda = classOf[GreetingLambda].getConstructor().newInstance()
    assertEquals(
      invoke(lambda, """{"name":"Zoë 🌍"}"""),
      """{"message":"Hello, Zoë 🌍","requestId":"req-1"}"""
    )
  }

  test(
    "streams a large event, flushes the response and leaves both AWS streams open"
  ) {
    val name  = "abc" * 100000
    val input =
      new ByteArrayInputStream(s"""{"name":"$name"}""".getBytes(UTF_8)):
        override def close(): Unit = fail("closed input")
    var flushed = false
    val output  = new ByteArrayOutputStream():
      override def flush(): Unit = flushed = true
      override def close(): Unit = fail("closed output")
    new GreetingLambda().handleRequest(input, output, new TestContext)
    assert(flushed)
    assertEquals(
      output.toString(UTF_8),
      s"""{"message":"Hello, $name","requestId":"req-1"}"""
    )
  }

  test(
    "the layer is eager and shared, but invocation scopes close after every call"
  ) {
    val acquired    = new AtomicInteger()
    val released    = new AtomicInteger()
    val finalized   = new AtomicInteger()
    val sharedLayer = ZLayer.scoped {
      ZIO.acquireRelease(ZIO.succeed {
        acquired.incrementAndGet()
        new AtomicInteger()
      })(_ => ZIO.succeed(released.incrementAndGet()).unit)
    }
    val lambda = new ZIOLambda[String, String]:
      type R = AtomicInteger
      override def layer                                   = sharedLayer
      override def handler(invocation: Invocation[String]) =
        for
          counter <- ZIO.service[AtomicInteger]
          _       <- ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit)
          count   <- ZIO.succeed(counter.incrementAndGet())
        yield Some(s"${invocation.event}-$count")
    assertEquals(acquired.get(), 1)
    assertEquals(invoke(lambda, "\"a\""), "\"a-1\"")
    assertEquals(finalized.get(), 1)
    assertEquals(invoke(lambda, "\"b\""), "\"b-2\"")
    assertEquals(finalized.get(), 2)
    assertEquals(acquired.get(), 1)
    assertEquals(released.get(), 0)
  }

  test(
    "failed initialization releases resources already acquired by the layer"
  ) {
    val released     = new AtomicInteger()
    val error        = new IllegalStateException("initialization failed")
    val failingLayer = ZLayer.scoped {
      ZIO.acquireRelease(ZIO.unit)(_ => ZIO.succeed(released.incrementAndGet()).unit) *>
        ZIO.fail(error).as("unreachable")
    }
    val failure = intercept[FiberFailure] {
      new ZIOLambda[String, String]:
        type R = String
        override def layer                                   = failingLayer
        override def handler(invocation: Invocation[String]) =
          ZIO.some(invocation.event)
    }
    assertEquals(failure.getCause, error)
    assertEquals(released.get(), 1)
  }

  test(
    "Simple builds its layer once during startup and passes the service to every invocation"
  ) {
    val acquired = new AtomicInteger()
    val released = new AtomicInteger()
    val lambda   = new ZIOLambda.Simple[String, String]:
      type R = AtomicInteger

      override def layer = ZLayer.scoped {
        ZIO.acquireRelease(ZIO.succeed {
          acquired.incrementAndGet()
          new AtomicInteger()
        })(_ => ZIO.succeed(released.incrementAndGet()).unit)
      }
      override def apply(event: String, context: Context, init: R) =
        ZIO.some(s"$event-${init.incrementAndGet()}")
    assertEquals(acquired.get(), 1)
    assertEquals(invoke(lambda, "\"a\""), "\"a-1\"")
    assertEquals(invoke(lambda, "\"b\""), "\"b-2\"")
    assertEquals(acquired.get(), 1)
    assertEquals(released.get(), 0)
  }

  test(
    "a val layer falls back to building on the first invocation, as in Feral"
  ) {
    val acquired = new AtomicInteger()
    def counter  = ZIO.succeed {
      acquired.incrementAndGet()
      new AtomicInteger()
    }
    val (full, fullWarning) = withStderr(new ZIOLambda[String, String]:
      type R = AtomicInteger
      override val layer                                   = ZLayer.fromZIO(counter)
      override def handler(invocation: Invocation[String]) =
        ZIO.serviceWith[AtomicInteger](count =>
          Some(s"${invocation.event}-${count.incrementAndGet()}")
        ))
    val (simple, simpleWarning) = withStderr(new ZIOLambda.Simple[String, String]:
      type R = AtomicInteger
      override val layer                                           = ZLayer.fromZIO(counter)
      override def apply(event: String, context: Context, init: R) =
        ZIO.some(s"$event-${init.incrementAndGet()}"))
    assert(fullWarning.contains("try replacing any `val`s"), fullWarning)
    assert(simpleWarning.contains("try replacing any `val`s"), simpleWarning)
    assertEquals(acquired.get(), 0)
    assertEquals(invoke(full, "\"a\""), "\"a-1\"")
    assertEquals(invoke(simple, "\"b\""), "\"b-1\"")
    assertEquals(invoke(full, "\"c\""), "\"c-2\"")
    assertEquals(acquired.get(), 2)
  }

  test(
    "malformed JSON and invalid event fields are rejected before the handler runs"
  ) {
    val lambda = new GreetingLambda()
    val _      = intercept[ParsingFailure](invoke(lambda, "{"))
    val error  = intercept[DecodingFailure](invoke(lambda, """{"name":1}"""))
    assert(error.getMessage.contains("name"))
  }

  test(
    "failure and None both finalize request resources and leave the handler usable"
  ) {
    val finalized = new AtomicInteger()
    val lambda    = new ZIOLambda.Simple[Boolean, Json]:
      type R = Unit
      override def layer                                            = ZLayer.succeed(())
      override def apply(event: Boolean, context: Context, init: R) =
        ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit) *>
          (if event then ZIO.fail(new IllegalArgumentException("bad event"))
           else ZIO.none)
    val failure = intercept[IllegalArgumentException](invoke(lambda, "true"))
    assertEquals(failure.getMessage, "bad event")
    assertEquals(finalized.get(), 1)
    assertEquals(invoke(lambda, "false"), "")
    assertEquals(finalized.get(), 2)
  }

  test(
    "deadline interrupts the invocation, closes its scope and fails with no response"
  ) {
    val finalized = new AtomicInteger()
    val lambda    = new ZIOLambda.Simple[Unit, Unit]:
      type R = Unit
      override def layer = ZLayer.succeed(())
      override def apply(
          event: Unit,
          context: Context,
          init: R
      ): ZIO[Scope, Throwable, Option[Unit]] =
        ZIO.addFinalizer(
          ZIO.succeed(finalized.incrementAndGet()).unit
        ) *> ZIO.never
    def timed(millis: Int) = new TestContext:
      override def getRemainingTimeInMillis() = millis
    val output  = new ByteArrayOutputStream()
    val timeout = intercept[TimeoutException](
      invoke(lambda, "{}", timed(250), output)
    )
    assertEquals(timeout.getMessage, "Invocation timed out after 250ms")
    assertEquals(output.size(), 0)
    assertEquals(finalized.get(), 1)
    val _ = intercept[TimeoutException](invoke(lambda, "{}", timed(0), output))
    assertEquals(output.size(), 0)
    assertEquals(finalized.get(), 1)
  }

  test(
    "context captures invocation metadata and reads remaining time on each execution"
  ) {
    val budget  = new AtomicInteger(10000)
    val context = new TestContext:
      override def getRemainingTimeInMillis() = budget.getAndDecrement()
    val lambda = new ZIOLambda.Simple[Json, Json]:
      type R = Unit
      override def layer                                     = ZLayer.succeed(())
      override def apply(event: Json, ctx: Context, init: R) =
        for
          first  <- ctx.remainingTime
          second <- ctx.remainingTime
          _      <- ZIO.attempt {
            assertEquals(first, Duration.fromMillis(9999))
            assertEquals(second, Duration.fromMillis(9998))
            assertEquals(ctx.functionName, "function")
            assertEquals(ctx.functionVersion, "42")
            assertEquals(ctx.invokedFunctionArn, "arn")
            assertEquals(ctx.memoryLimitInMB, 512)
            assertEquals(ctx.logGroupName, "group")
            assertEquals(ctx.logStreamName, "stream")
            assertEquals(ctx.identity, None)
            assertEquals(ctx.clientContext, None)
          }
        yield Some(event)
    assertEquals(invoke(lambda, """{ "a": 1 }""", context), """{"a":1}""")
  }

  test(
    "Cognito and mobile context retain valid custom JSON and ignore malformed values"
  ) {
    val ctx = Context.fromJava(new TestContext:
      override def getIdentity() = new aws.CognitoIdentity:
        override def getIdentityId()     = "id"
        override def getIdentityPoolId() = "pool"
      override def getClientContext() = new aws.ClientContext:
        override def getClient() = new aws.Client:
          override def getInstallationId() = "installation"
          override def getAppTitle()       = "app"
          override def getAppVersionName() = "version"
          override def getAppVersionCode() = "code"
          override def getAppPackageName() = "package"
        override def getEnvironment() = java.util.Map.of(
          "platformVersion",
          "17",
          "platform",
          "ios",
          "make",
          "make",
          "model",
          "model",
          "locale",
          "fr"
        )
        override def getCustom() =
          java.util.Map.of("key", "[1,true]", "bad", "{"))
    assertEquals(ctx.identity, Some(CognitoIdentity("id", "pool")))
    val mobile = ctx.clientContext.get
    assertEquals(
      mobile.client,
      ClientContextClient("installation", "app", "version", "code", "package")
    )
    assertEquals(
      mobile.env,
      ClientContextEnv("17", "ios", "make", "model", "fr")
    )
    assertEquals(mobile.custom.toJson.noSpaces, """{"key":[1,true]}""")
  }
end ZIOLambdaSuite
