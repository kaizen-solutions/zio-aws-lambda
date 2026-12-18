package zio.aws.lambda

import io.circe.*
import io.circe.syntax.*
import zio.*

import java.io.{InputStream, OutputStream}

abstract class ZIOLambdaCirce[Event: Decoder, Result: Encoder] extends ZIOLambda:

  def apply(event: Event, context: Context): RIO[R & Scope, Option[Result]]

  override def apply(
      input: InputStream,
      output: OutputStream,
      context: Context
  ): RIO[R & Scope, Unit] =
    ZIO
      .attempt(LambdaJson.read(input).as[Event].fold(throw _, identity))
      .flatMap(event => apply(event, context))
      .map:
        case None      => ()
        case Some(out) => LambdaJson.write(out.asJson, output)
