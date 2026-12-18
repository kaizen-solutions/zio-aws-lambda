# zio-aws-lambda

Write AWS Lambda functions in Scala 3 with ZIO on the [AWS Lambda Java runtime](https://docs.aws.amazon.com/lambda/latest/dg/lambda-java.html).
Based on [Feral's JVM platform](https://github.com/typelevel/feral).

## Choose a module

Add the module you need to `build.sbt`. Both JSON modules include core automatically.

| Use case                                                | sbt artifact                                       | Handler                                 |
| ------------------------------------------------------- | -------------------------------------------------- | --------------------------------------- |
| Raw streams or custom formats                           | [`zio-aws-lambda-core`](#raw-streams)              | `ZIOLambda`                             |
| Existing Circe decoders and encoders                    | [`zio-aws-lambda-circe`](#circe)                   | `ZIOLambdaCirce[Event, Result]`         |
| Direct JSON decoding and encoding with `JsonValueCodec` | [`zio-aws-lambda-jsoniter-scala`](#jsoniter-scala) | `ZIOLambdaJsoniterScala[Event, Result]` |

Replace `<version>` with the version from a [release](https://github.com/kaizen-solutions/zio-aws-lambda/releases) that includes these modules. To try this checkout before release, run `sbt publishLocal` in the repository root and use the snapshot version printed by sbt.

## Raw streams

```scala
libraryDependencies += "io.kaizen-solutions" %% "zio-aws-lambda-core" % "<version>"
```

Implement `apply(input, output, context)` to read the request and write the response. This example echoes the request bytes.

```scala
package example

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

## Circe

```scala
libraryDependencies += "io.kaizen-solutions" %% "zio-aws-lambda-circe" % "<version>"
```

```scala
package example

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
  "io.kaizen-solutions" %% "zio-aws-lambda-jsoniter-scala" % "<version>",
  "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % "2.45.0" % Provided
)
```

```scala
package example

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

  override def apply(event: Greeting, context: Context) =
    ZIO.some(Response(s"Hello, ${event.name}", context.awsRequestId))
```

Override `readerConfig` in your Jsoniter-Scala handler to customize decoding. Starting from `super.readerConfig` keeps hex dumps disabled in parse errors.

```scala
override protected val readerConfig =
  ReaderConfig
    .withAppendHexDumpToParseException(false)
    .withPreferredBufSize(65536)
```

## Handler configuration

- Both JSON handlers write a response for `Some(result)` and leave the output empty for `None`.
- Define `layer` with `def` to initialize shared dependencies once per handler instance.
- Read raw client data via `ClientContext.rawCustom`. With the Circe module, `import zio.aws.lambda.custom` enables `clientContext.custom`, which parses valid JSON values and skips malformed ones.
- Declare services in `R` (e.g. `Database & Cache`). In `apply`, use `ZIO.service[Database]` or call effects that require those services directly.
- For [SnapStart](https://docs.aws.amazon.com/lambda/latest/dg/snapstart-activate.html), override `beforeCheckpoint` or `afterRestore` as needed.

## Performance

Each handler instance reuses its ZIO runtime and dependencies across invocations. Both JSON modules use `jsoniter-scala` to read and write Lambda streams. The Circe module uses a Circe JSON value between the stream and your codecs. The Jsoniter-Scala module decodes and encodes your types directly.
