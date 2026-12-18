package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import org.crac
import zio.{Duration, FiberFailure, Ref, Scope, ZIO, ZLayer}
import zio.test.*

import java.io.{ByteArrayOutputStream, InputStream, OutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeoutException

object ZIOLambdaSuite extends ZIOSpecDefault:
  import LambdaTestSupport.*

  private def read(input: InputStream) = ZIO.attempt(new String(input.readAllBytes(), UTF_8))

  private def write(output: OutputStream, value: String) =
    ZIO.attempt(output.write(value.getBytes(UTF_8)))

  private def withStderr[A](body: => A): (A, String) =
    val buffer   = new ByteArrayOutputStream()
    val original = System.err
    System.setErr(new PrintStream(buffer, true, UTF_8))
    try (body, buffer.toString(UTF_8))
    finally System.setErr(original)

  override def spec = suite("ZIOLambda")(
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
      val lambda = new ZIOLambda:
        type R = AtomicInteger
        override def layer = sharedLayer

        override def apply(input: InputStream, output: OutputStream, context: Context) =
          for
            counter <- ZIO.service[AtomicInteger]
            _       <- ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit)
            count   <- ZIO.succeed(counter.incrementAndGet())
            event   <- read(input)
            _       <- write(output, s"$event-$count")
          yield ()

      val atStartup  = acquired.get()
      val first      = invokeLambda(lambda, "a")
      val afterFirst = finalized.get()
      val second     = invokeLambda(lambda, "b")

      assertTrue(
        atStartup == 1,
        first == "a-1",
        afterFirst == 1,
        second == "b-2",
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
          new ZIOLambda:
            type R = String

            override def layer = failingLayer

            override def apply(input: InputStream, output: OutputStream, context: Context) =
              ZIO.unit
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
    test("apply can compose effects that require multiple services") {
      val lambda = new ZIOLambda:
        type R = String & Ref[Int]
        override def layer = ZLayer.succeed("hello") ++ ZLayer.fromZIO(Ref.make(0))

        override def apply(input: InputStream, output: OutputStream, context: Context) =
          for
            greeting <- ZIO.service[String]
            count    <- ZIO.serviceWithZIO[Ref[Int]](_.updateAndGet(_ + 1))
            event    <- read(input)
            _        <- write(output, s"$greeting $event #$count")
          yield ()

      val first  = invokeLambda(lambda, "Ada")
      val second = invokeLambda(lambda, "Bo")
      assertTrue(first == "hello Ada #1", second == "hello Bo #2")
    },
    test("a val layer builds once per handler on its first invocation") {
      val acquired = new AtomicInteger()
      class CounterLambda extends ZIOLambda:
        type R = AtomicInteger
        override val layer = ZLayer.fromZIO(ZIO.succeed {
          acquired.incrementAndGet()
          new AtomicInteger()
        })
        override def apply(input: InputStream, output: OutputStream, context: Context) =
          for
            count <- ZIO.service[R]
            event <- read(input)
            _     <- write(output, s"$event-${count.incrementAndGet()}")
          yield ()

      val (lambda, warning) = withStderr(new CounterLambda)
      val (other, _)        = withStderr(new CounterLambda)
      val atStartup         = acquired.get()
      val first             = invokeLambda(lambda, "a")
      val second            = invokeLambda(other, "b")
      val third             = invokeLambda(lambda, "c")
      assertTrue(
        warning.contains("try replacing any `val`s"),
        atStartup == 0,
        first == "a-1",
        second == "b-1",
        third == "c-2",
        acquired.get() == 2
      )
    },
    test("CRaC hooks share the handler's services and close a fresh scope per callback") {
      val lambda = new ZIOLambda:
        type R = Ref[String]
        override def layer = ZLayer.fromZIO(Ref.make(""))

        private def record(name: String) =
          ZIO.serviceWithZIO[R] { log =>
            log.update(_ + name) *> ZIO.addFinalizer(log.update(_ + "!")).unit
          }

        override def beforeCheckpoint = record("checkpoint")
        override def afterRestore     = record("restore")

        override def apply(input: InputStream, output: OutputStream, context: Context) =
          ZIO.serviceWithZIO[R]: log =>
            log.get.flatMap(write(output, _))

      val context = crac.Core.getGlobalContext()
      val initial = invokeLambda(lambda, "a")
      lambda.cracResource.beforeCheckpoint(context)
      lambda.cracResource.afterRestore(context)
      val restored = invokeLambda(lambda, "b")
      lambda.cracResource.afterRestore(context)
      val again = invokeLambda(lambda, "c")

      assertTrue(
        initial == "",
        restored == "checkpoint!restore!",
        again == "checkpoint!restore!restore!"
      )
    },
    test("the default checkpoint hook builds a deferred layer once before the first request") {
      val acquired = new AtomicInteger()
      val lambda   = new ZIOLambda:
        type R = Int
        override val layer = ZLayer.fromZIO(ZIO.succeed(acquired.incrementAndGet()))
        override def apply(input: InputStream, output: OutputStream, context: Context) =
          ZIO.serviceWithZIO[Int](n => write(output, n.toString))

      val startup = acquired.get()
      val context = crac.Core.getGlobalContext()
      lambda.cracResource.beforeCheckpoint(context)
      val checkpoint = acquired.get()
      lambda.cracResource.afterRestore(context)
      val response = invokeLambda(lambda, "a")
      assertTrue(startup == 0, checkpoint == 1, acquired.get() == 1, response == "1")
    },
    test("CRaC receives hook failures after finalizers run") {
      val finalized       = new AtomicInteger()
      val checkpointError = new IllegalStateException("checkpoint failed")
      val restoreError    = new IllegalStateException("restore failed")
      val lambda          = new ZIOLambda:
        type R = Unit
        override def layer                 = ZLayer.succeed(())
        private def fail(error: Throwable) =
          ZIO.addFinalizer(ZIO.succeed(finalized.incrementAndGet()).unit) *> ZIO.fail(error)
        override def beforeCheckpoint = fail(checkpointError)
        override def afterRestore     = fail(restoreError)
        override def apply(input: InputStream, output: OutputStream, context: Context) = ZIO.unit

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
      "deadline interrupts the invocation, closes its scope and fails with no response"
    ) {
      val finalized = new AtomicInteger()
      val lambda    = new ZIOLambda:
        type R = Unit
        override def layer = ZLayer.succeed(())
        override def apply(
            input: InputStream,
            output: OutputStream,
            context: Context
        ): ZIO[Scope, Throwable, Unit] =
          ZIO.addFinalizer(
            ZIO.succeed(finalized.incrementAndGet()).unit
          ) *> ZIO.never
      def timed(millis: Int) = new TestContext:
        override def getRemainingTimeInMillis() = millis
      val output = new ByteArrayOutputStream()
      for
        timeout <- ZIO.attempt(invokeLambda(lambda, "", timed(250), output)).flip
        bytesAfterTimeout     = output.size()
        finalizedAfterTimeout = finalized.get()
        expired <- ZIO.attempt(invokeLambda(lambda, "", timed(0), output)).flip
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
        val lambda = new ZIOLambda:
          type R = Unit
          override def layer = ZLayer.succeed(())
          override def apply(input: InputStream, output: OutputStream, ctx: Context) =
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
              _ <- ZIO.attempt(input.transferTo(output))
            yield ()
        val response = invokeLambda(lambda, "raw input", context)
        checks.get.map(_ && assertTrue(response == "raw input"))
      }
    },
    test(
      "Cognito and mobile context preserve raw custom values"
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
        mobile.rawCustom == Map("key" -> "[1,true]", "bad" -> "{")
      )
    }
  ) @@ TestAspect.blocking
end ZIOLambdaSuite
