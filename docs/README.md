# zio-aws-lambda

Write AWS Lambda functions in Scala 3 with ZIO on the [AWS Lambda Java runtime](https://docs.aws.amazon.com/lambda/latest/dg/lambda-java.html).
Based on [Feral's JVM platform](https://github.com/typelevel/feral).

## Choose a module

Add the module you need to `build.sbt`. The ZStreams and JSON modules include core automatically.

| Use case                      | sbt artifact                                       | Handler                                 |
| ----------------------------- | -------------------------------------------------- | --------------------------------------- |
| Raw streams or custom formats | [`zio-aws-lambda-core`](#raw-streams)              | `ZIOLambda`                             |
| ZIO byte streams              | [`zio-aws-lambda-zstreams`](#zstreams)             | `ZIOLambdaZStreams`                     |
| Circe codecs                  | [`zio-aws-lambda-circe`](#circe)                   | `ZIOLambdaCirce[Event, Result]`         |
| Jsoniter-scala codecs         | [`zio-aws-lambda-jsoniter-scala`](#jsoniter-scala) | `ZIOLambdaJsoniterScala[Event, Result]` |

Use a version from a [release](https://github.com/kaizen-solutions/zio-aws-lambda/releases) that includes these modules. To try this checkout before release, run `sbt publishLocal` in the repository root and use the snapshot version printed by sbt.

## Raw streams

```scala
libraryDependencies += "io.kaizen-solutions" %% "zio-aws-lambda-core" % "@VERSION@"
```

Implement `apply(input, output, context)` to read the request and write the response. This example echoes the request bytes.

```scala mdoc:reset:silent
import java.io.{InputStream, OutputStream}
import zio.{ZIO, ZLayer}
import zio.aws.lambda.{Context, ZIOLambda}

final class EchoLambda extends ZIOLambda:
  type R = Unit
  override def layer = ZLayer.succeed(())

  override def apply(input: InputStream, output: OutputStream, context: Context) =
    ZIO.attempt {
      input.transferTo(output)
      output.flush()
    }
```

## ZStreams

```scala
libraryDependencies += "io.kaizen-solutions" %% "zio-aws-lambda-zstreams" % "@VERSION@"
```

Implement `apply(context)` to return a `ZPipeline` that transforms request bytes into response bytes. The handler writes each response chunk as it arrives, flushes the output on success, and closes both Java streams when the invocation scope exits. Return `ZPipeline.take[Byte](0)` for an empty response.

```scala mdoc:reset:silent
import zio.ZLayer
import zio.aws.lambda.{Context, ZIOLambdaZStreams}
import zio.stream.ZPipeline

final class EchoLambda extends ZIOLambdaZStreams:
  type R = Unit
  override def layer = ZLayer.succeed(())

  override def apply(context: Context) = ZPipeline.identity[Byte]
```

## Circe

```scala
libraryDependencies += "io.kaizen-solutions" %% "zio-aws-lambda-circe" % "@VERSION@"
```

```scala mdoc:reset:silent
import io.circe.{Decoder, Encoder}
import zio.{ZIO, ZLayer}
import zio.aws.lambda.{Context, ZIOLambdaCirce}

final case class Greeting(name: String) derives Decoder
final case class Response(message: String, requestId: String) derives Encoder.AsObject

final class GreetingLambda extends ZIOLambdaCirce[Greeting, Response]:
  type R = Unit
  override def layer = ZLayer.succeed(())

  override def apply(event: Greeting, context: Context) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))
```

## Jsoniter-Scala

Provide a `JsonValueCodec` for each input and output type. The example uses `JsonCodecMaker.make` to derive both codecs at compile time. Omit `jsoniter-scala-macros` if you already have codecs.

```scala
libraryDependencies ++= Seq(
  "io.kaizen-solutions" %% "zio-aws-lambda-jsoniter-scala" % "@VERSION@",
  "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % "2.45.0" % Provided
)
```

The optional `readerConfig` override customizes decoding and keeps hex dumps disabled in parse errors.

```scala mdoc:reset:silent
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import zio.{ZIO, ZLayer}
import zio.aws.lambda.{Context, ZIOLambdaJsoniterScala}

final case class Greeting(name: String)
final case class Response(message: String, requestId: String)

given JsonValueCodec[Greeting] = JsonCodecMaker.make
given JsonValueCodec[Response] = JsonCodecMaker.make

final class GreetingLambda extends ZIOLambdaJsoniterScala[Greeting, Response]:
  type R = Unit
  override def layer = ZLayer.succeed(())

  override protected val readerConfig =
    super.readerConfig.withPreferredBufSize(65536)

  override def apply(event: Greeting, context: Context) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))
```

## Handler configuration

- Both JSON handlers write a response for `Some(result)` and leave the output empty for `None`.
- Define `layer` with `def` to initialize shared dependencies once per handler instance.
- Read raw client data via `ClientContext.rawCustom`. With the Circe module, `import zio.aws.lambda.custom` enables `clientContext.custom`, which parses valid JSON values and skips malformed ones.
- Declare services in `R` (e.g. `Database & Cache`). In `apply`, use `ZIO.service[Database]` or call effects that require those services directly.
- For [SnapStart](https://docs.aws.amazon.com/lambda/latest/dg/snapstart-activate.html), override `beforeCheckpoint` or `afterRestore` as needed.

## Performance

Each handler instance reuses its ZIO runtime and dependencies across invocations. Both JSON modules use `jsoniter-scala` to read and write Lambda streams. The Circe module uses a Circe JSON value between the stream and your codecs. The Jsoniter-Scala module decodes and encodes your types directly.
