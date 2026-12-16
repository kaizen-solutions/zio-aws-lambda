# zio-aws-lambda

Write AWS Lambda functions in Scala 3 with ZIO.
Based on [Feral's JVM Platform](https://github.com/typelevel/feral) which uses the [AWS Lambda Java Runtime](https://docs.aws.amazon.com/lambda/latest/dg/lambda-java.html).

```scala
libraryDependencies += "io.kaizen-solutions" %% "zio-aws-lambda" % "<see Github release for latest version>"
```

## Write a handler

```scala
package example

import io.circe.{Decoder, Encoder}
import zio.{ZIO, ZLayer}
import zio.aws.lambda.{Context, ZIOLambda}

final case class Greeting(name: String) derives Decoder
final case class Response(message: String, requestId: String) derives Encoder.AsObject

final class GreetingLambda extends ZIOLambda[Greeting, Response]:
  type R = Unit
  override def layer = ZLayer.succeed(())

  override def apply(event: Greeting, context: Context) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))
```

- Define `layer` with `def` to initialize shared dependencies once per handler instance.
- Declare services in `R` (e.g. `Database & Cache`). In `apply`, use `ZIO.service[Database]` or call effects that require those services directly.
- For [SnapStart](https://docs.aws.amazon.com/lambda/latest/dg/snapstart-activate.html), override `beforeCheckpoint` or `afterRestore` as needed.

## Performance

Each handler instance reuses its ZIO runtime and dependencies across invocations. `jsoniter-scala` reads and writes JSON directly on the Lambda streams while preserving Circe codecs. This avoids the two 1 MiB buffers Jawn's channel parser allocated per request (that Feral uses).
