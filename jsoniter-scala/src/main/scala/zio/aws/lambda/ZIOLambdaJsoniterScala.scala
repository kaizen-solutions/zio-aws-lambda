package zio.aws.lambda

import com.github.plokhotnyuk.jsoniter_scala.core.*
import zio.{RIO, Scope, ZIO}

import java.io.{InputStream, OutputStream}

abstract class ZIOLambdaJsoniterScala[Event: JsonValueCodec, Result: JsonValueCodec]
    extends ZIOLambda:
  private val defaultReaderConfig = ReaderConfig.withAppendHexDumpToParseException(false)

  protected def readerConfig: ReaderConfig = defaultReaderConfig

  def apply(event: Event, context: Context): RIO[R & Scope, Option[Result]]

  final override def apply(
      input: InputStream,
      output: OutputStream,
      context: Context
  ): RIO[R & Scope, Unit] =
    ZIO
      .attempt(readFromStream[Event](input, readerConfig))
      .flatMap(event => apply(event, context))
      .flatMap:
        case None         => ZIO.unit
        case Some(result) =>
          ZIO.attempt:
            writeToStream(result, output)
            output.flush()
