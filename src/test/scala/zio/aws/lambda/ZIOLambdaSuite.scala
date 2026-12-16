package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import io.circe.*
import org.crac
import zio.{Duration, FiberFailure, Ref, Scope, ZIO, ZLayer}
import zio.test.*
import zio.test.Assertion.{containsString, hasMessage, isSubtype, throws, throwsA}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeoutException

final case class Greeting(name: String) derives Decoder
final case class Response(message: String, requestId: String) derives Encoder.AsObject

final class GreetingLambda extends ZIOLambda.Simple[Greeting, Response]:
  type R = Unit

  override val layer = ZLayer.succeed(())

  override def apply(event: Greeting, context: Context, init: R) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))

object ZIOLambdaSuite extends ZIOSpecDefault:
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

  override def spec = suite("ZIOLambda")(
    test(
      "AWS can instantiate the handler and the derived codecs handle UTF-8 events and results"
    ) {
      val lambda   = classOf[GreetingLambda].getConstructor().newInstance()
      val response = invoke(lambda, """{"name":"Zoë 🌍"}""")
      assertTrue(response == """{"message":"Hello, Zoë 🌍","requestId":"req-1"}""")
    },
    test(
      "Circe JSON round-trips nulls, large integers and high-precision decimals"
    ) {
      val lambda = new ZIOLambda[Json, Json]:
        type R = Unit
        override def layer                                 = ZLayer.succeed(())
        override def handler(invocation: Invocation[Json]) = ZIO.some(invocation.event)

      val json =
        """{"values":[null,9223372036854775808,1.23456789012345678901234567890123456789]}"""
      assertTrue(invoke(lambda, json) == json, invoke(lambda, "null") == "null")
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
        override def layer = sharedLayer

        override def handler(invocation: Invocation[String]) =
          for
            counter <- ZIO.service[AtomicInteger]
            _       <- ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit)
            count   <- ZIO.succeed(counter.incrementAndGet())
          yield Option(s"${invocation.event}-$count")

      val atStartup  = acquired.get()
      val first      = invoke(lambda, "\"a\"")
      val afterFirst = finalized.get()
      val second     = invoke(lambda, "\"b\"")

      assertTrue(
        atStartup == 1,
        first == "\"a-1\"",
        afterFirst == 1,
        second == "\"b-2\"",
        finalized.get() == 2,
        acquired.get() == 1,
        released.get() == 0
      )
    },
    test(
      "failed initialization releases resources already acquired by the layer"
    ) {
      val released     = new AtomicInteger()
      val error        = new IllegalStateException("initialization failed")
      val failingLayer = ZLayer.scoped {
        ZIO.acquireRelease(ZIO.unit)(_ => ZIO.succeed(released.incrementAndGet()).unit) *>
          ZIO.fail(error).as("unreachable")
      }
      ZIO
        .attempt {
          new ZIOLambda[String, String]:
            type R = String

            override def layer = failingLayer

            override def handler(invocation: Invocation[String]) =
              ZIO.some(invocation.event)
        }
        .flip
        .map { failure =>
          assertTrue(
            failure.isInstanceOf[FiberFailure],
            failure.getCause == error,
            released.get() == 1
          )
        }
    },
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
      val atStartup = acquired.get()
      val first     = invoke(lambda, "\"a\"")
      val second    = invoke(lambda, "\"b\"")
      assertTrue(
        atStartup == 1,
        first == "\"a-1\"",
        second == "\"b-2\"",
        acquired.get() == 1,
        released.get() == 0
      )
    },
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
      val atStartup = acquired.get()
      val first     = invoke(full, "\"a\"")
      val second    = invoke(simple, "\"b\"")
      val third     = invoke(full, "\"c\"")
      assertTrue(
        fullWarning.contains("try replacing any `val`s"),
        simpleWarning.contains("try replacing any `val`s"),
        atStartup == 0,
        first == "\"a-1\"",
        second == "\"b-1\"",
        third == "\"c-2\"",
        acquired.get() == 2
      )
    },
    test("CRaC hooks share the handler's services and close a fresh scope per callback") {
      val lambda = new ZIOLambda.Simple[String, String]:
        type R = Ref[String]
        override def layer = ZLayer.fromZIO(Ref.make(""))

        private def record(name: String) =
          ZIO.serviceWithZIO[R] { log =>
            log.update(_ + name) *> ZIO.addFinalizer(log.update(_ + "!")).unit
          }

        override def beforeCheckpoint                               = record("checkpoint")
        override def afterRestore                                   = record("restore")
        override def apply(event: String, context: Context, log: R) = log.get.asSome

      val context = crac.Core.getGlobalContext()
      val initial = invoke(lambda, "\"a\"")
      lambda.cracResource.beforeCheckpoint(context)
      lambda.cracResource.afterRestore(context)
      val restored = invoke(lambda, "\"b\"")
      lambda.cracResource.afterRestore(context)
      val again = invoke(lambda, "\"c\"")

      assertTrue(
        initial == "\"\"",
        restored == "\"checkpoint!restore!\"",
        again == "\"checkpoint!restore!restore!\""
      )
    },
    test("the default checkpoint hook builds a deferred layer once before the first request") {
      val acquired = new AtomicInteger()
      val lambda   = new ZIOLambda[String, String]:
        type R = Int
        override val layer = ZLayer.fromZIO(ZIO.succeed(acquired.incrementAndGet()))
        override def handler(invocation: Invocation[String]) =
          ZIO.serviceWith[Int](n => Some(n.toString))

      val startup = acquired.get()
      val context = crac.Core.getGlobalContext()
      lambda.cracResource.beforeCheckpoint(context)
      val checkpoint = acquired.get()
      lambda.cracResource.afterRestore(context)
      val response = invoke(lambda, "\"a\"")
      assertTrue(startup == 0, checkpoint == 1, acquired.get() == 1, response == "\"1\"")
    },
    test("CRaC receives hook failures after finalizers run") {
      val finalized       = new AtomicInteger()
      val checkpointError = new IllegalStateException("checkpoint failed")
      val restoreError    = new IllegalStateException("restore failed")
      val lambda          = new ZIOLambda[String, String]:
        type R = Unit
        override def layer                 = ZLayer.succeed(())
        private def fail(error: Throwable) =
          ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit) *> ZIO.fail(error)
        override def beforeCheckpoint                        = fail(checkpointError)
        override def afterRestore                            = fail(restoreError)
        override def handler(invocation: Invocation[String]) = ZIO.none

      val context = crac.Core.getGlobalContext()
      for
        checkpoint <- ZIO.attempt(lambda.cracResource.beforeCheckpoint(context)).flip
        afterCheckpoint = finalized.get()
        restore <- ZIO.attempt(lambda.cracResource.afterRestore(context)).flip
      yield assertTrue(
        checkpoint == checkpointError,
        afterCheckpoint == 1,
        restore == restoreError,
        finalized.get() == 2
      )
    },
    test(
      "malformed JSON and invalid event fields are rejected before the handler runs"
    ) {
      val lambda = new GreetingLambda()
      assert(invoke(lambda, "{"))(throwsA[ParsingFailure]) &&
      assert(invoke(lambda, """{"name":1}"""))(
        throws(isSubtype[DecodingFailure](hasMessage(containsString("name"))))
      )
    },
    test(
      "trailing JSON fails without dumping the request in the error message"
    ) {
      ZIO.attempt(invoke(new GreetingLambda(), """{"name":"private"} {}""")).flip.map { error =>
        assertTrue(error.isInstanceOf[ParsingFailure], !error.getMessage.contains("private"))
      }
    },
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
      for
        failure <- ZIO.attempt(invoke(lambda, "true")).flip
        afterFailure = finalized.get()
        response <- ZIO.attempt(invoke(lambda, "false"))
      yield assertTrue(
        failure.isInstanceOf[IllegalArgumentException],
        failure.getMessage == "bad event",
        afterFailure == 1,
        response == "",
        finalized.get() == 2
      )
    },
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
      val output = new ByteArrayOutputStream()
      for
        timeout <- ZIO.attempt(invoke(lambda, "{}", timed(250), output)).flip
        bytesAfterTimeout     = output.size()
        finalizedAfterTimeout = finalized.get()
        expired <- ZIO.attempt(invoke(lambda, "{}", timed(0), output)).flip
      yield assertTrue(
        timeout.isInstanceOf[TimeoutException],
        timeout.getMessage == "Invocation timed out after 250ms",
        bytesAfterTimeout == 0,
        finalizedAfterTimeout == 1,
        expired.isInstanceOf[TimeoutException],
        output.size() == 0,
        finalized.get() == 1
      )
    },
    test(
      "context captures invocation metadata and reads remaining time on each execution"
    ) {
      val budget  = new AtomicInteger(10000)
      val context = new TestContext:
        override def getRemainingTimeInMillis() = budget.getAndDecrement()
      Ref.make(assertNever("handler was not invoked")).flatMap { checks =>
        val lambda = new ZIOLambda.Simple[Json, Json]:
          type R = Unit
          override def layer                                     = ZLayer.succeed(())
          override def apply(event: Json, ctx: Context, init: R) =
            for
              first  <- ctx.remainingTime
              second <- ctx.remainingTime
              _      <- checks.set(
                assertTrue(
                  first == Duration.fromMillis(9999),
                  second == Duration.fromMillis(9998),
                  ctx.functionName == "function",
                  ctx.functionVersion == "42",
                  ctx.invokedFunctionArn == "arn",
                  ctx.memoryLimitInMB == 512,
                  ctx.logGroupName == "group",
                  ctx.logStreamName == "stream",
                  ctx.identity.isEmpty,
                  ctx.clientContext.isEmpty
                )
              )
            yield Some(event)
        val response = invoke(lambda, """{ "a": 1 }""", context)
        checks.get.map(_ && assertTrue(response == """{"a":1}"""))
      }
    },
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
      val mobile = ctx.clientContext.get
      assertTrue(
        ctx.identity == Some(CognitoIdentity("id", "pool")),
        mobile.client == ClientContextClient("installation", "app", "version", "code", "package"),
        mobile.env == ClientContextEnv("17", "ios", "make", "model", "fr"),
        mobile.custom.toJson.noSpaces == """{"key":[1,true]}"""
      )
    }
  ) @@ TestAspect.blocking
end ZIOLambdaSuite
