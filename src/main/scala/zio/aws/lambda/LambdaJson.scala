package zio.aws.lambda

import com.github.plokhotnyuk.jsoniter_scala.circe.JsoniterScalaCodec.jsonC3c
import com.github.plokhotnyuk.jsoniter_scala.core.*
import io.circe.{Json, ParsingFailure}

import java.io.{InputStream, OutputStream}

private[lambda] object LambdaJson:
  // Lambda can log parse errors. Keep request bytes out of the exception message.
  private val config = ReaderConfig.withAppendHexDumpToParseException(false)

  inline def read(input: InputStream): Json =
    try readFromStream[Json](input, config)
    catch case error: JsonReaderException => throw ParsingFailure(error.getMessage, error)

  inline def parseCustom(value: String): Option[Json] =
    try Some(readFromString[Json](value, config))
    catch case _: JsonReaderException => None

  inline def write(json: Json, output: OutputStream): Unit =
    writeToStream(json, output)
    output.flush()
