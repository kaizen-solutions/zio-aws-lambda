# zio-aws-lambda

Scala 3 port of [Feral's JVM Lambda handler](https://github.com/typelevel/feral/tree/682914dae5bac4956b967262dbb9dd21b3c7d02f/lambda/jvm/src/main/scala/feral/lambda). Implements AWS `RequestStreamHandler` with ZIO 2 and Circe. `jsoniter-scala-circe` reads and writes Circe JSON directly on the AWS streams.

## Write a handler

Use a public class with a no-argument constructor. Set the AWS handler to `example.GreetingLambda` for this example.

```scala
package example

import io.circe.{Decoder, Encoder}
import zio.{ZIO, ZLayer}
import zio.aws.lambda.{Context, ZIOLambda}

final case class Greeting(name: String) derives Decoder
final case class Response(message: String, requestId: String) derives Encoder.AsObject

final class GreetingLambda extends ZIOLambda.Simple[Greeting, Response]:
  type R = Unit
  override def layer = ZLayer.succeed(())

  override def apply(event: Greeting, context: Context, init: R) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))
```

The event needs a Circe `Decoder` and the result an `Encoder`. In Scala 3, `derives` generates both. An input of `{"name":"Ada"}` produces `{"message":"Hello, Ada","requestId":"…"}`. Return `ZIO.none` to write no response. Decode errors and handler failures propagate to the AWS caller.

The jsoniter-scala adapter limits JSON nesting to 128 levels on input and output. Its default digit and scale limits apply when parsing numbers. Malformed requests raise Circe `ParsingFailure`, while valid JSON that fails the event decoder raises `DecodingFailure`.

## Share resources across invocations

As in Feral's `Simple`, every `apply` receives a value that was set up once. Set `type R` and build the value with `layer`. The layer is built once per instance, during Lambda's init phase. This counter starts over on each new instance.

Every `Simple` handler must set `R` to a concrete type and define `layer`. ZIO keeps the value in its environment, which needs a `Tag` and rejects `null`. Use `type R = Unit` and `ZLayer.succeed(())` when a handler needs nothing.

```scala
package example

import zio.{Ref, ZLayer}
import zio.aws.lambda.{Context, ZIOLambda}

final class CounterLambda extends ZIOLambda.Simple[String, String]:
  type R = Ref[Int]
  override def layer = ZLayer.fromZIO(Ref.make(0))

  override def apply(event: String, context: Context, counter: Ref[Int]) =
    counter.updateAndGet(_ + 1).map(count => Some(s"$event #$count"))
```

To read the ZIO environment directly, for example to use several services, extend `ZIOLambda` and define the `R` type member, `layer` and `handler`.

```scala
package example

import zio.{Ref, ZIO, ZLayer}
import zio.aws.lambda.{Invocation, ZIOLambda}

final class CounterServiceLambda extends ZIOLambda[String, String]:
  type R = Ref[Int]
  def layer = ZLayer.fromZIO(Ref.make(0))

  def handler(invocation: Invocation[String]) =
    for
      counter <- ZIO.service[Ref[Int]]
      count   <- counter.updateAndGet(_ + 1)
    yield Some(s"${invocation.event} #$count")
```

- Define `layer` with `def`. A subclass `val` is still `null` while the base class constructor runs. In that case the handler prints a warning and builds the layer at the first checkpoint or invocation, whichever comes first.
- For a shared client or pool, use `ZLayer.scoped` with `ZIO.acquireRelease`. As in Feral, the handler has no `close()`, so the layer lasts as long as the JVM. ZIO's JVM shutdown hook releases it on a clean shutdown, which Lambda only performs when the function has a registered extension. Don't rely on the hook for work that must happen.
- Each handler runs in a fresh `Scope`. Resources acquired there are released on success, failure, or interruption.
- `context.remainingTime` reads the current AWS budget each time it runs. The handler uses the budget left after decoding. As in Feral, a timeout interrupts the handler, writes no response and throws `java.util.concurrent.TimeoutException`, so AWS records the invocation as failed. The handler does not start if no time is left. Allow time for finalizers and response encoding.

## SnapStart and CRaC

`ZIOLambda` and `ZIOLambda.Simple` register with CRaC automatically. Both hooks are optional and default to `ZIO.unit`. For example, a handler with `type R = Client` can warm up the client before the snapshot and check its connections after each restore.

```scala
override def beforeCheckpoint =
  ZIO.serviceWithZIO[Client](_.warmUp)

override def afterRestore =
  ZIO.serviceWithZIO[Client](_.validateConnections)
```

Each hook returns `RIO[R & Scope, Unit]` and uses the same services as the handler. CRaC waits for the effect and its scope finalizers to finish. Failures propagate to CRaC. Keep long-lived resources in `layer`, since each hook's scope closes when the callback returns.

[Enable SnapStart](https://docs.aws.amazon.com/lambda/latest/dg/snapstart-activate.html) on published Lambda versions. Lambda allows 10 seconds for runtime loading and all [after-restore hooks](https://docs.aws.amazon.com/lambda/latest/dg/snapstart-runtime-hooks-java.html) combined. Ordinary invocations run neither hook.

Run `sbt test` for local invocation and lifecycle tests. The port covers the JVM handler and context. Supply your own event types.

Adapted from Feral, copyright 2021 Typelevel, under the [Apache License 2.0](src/main/resources/META-INF/LICENSE-feral.txt).
