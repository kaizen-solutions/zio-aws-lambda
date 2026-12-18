package zio.aws.lambda

import zio.{ZIO, ZLayer}
import zio.stream.{ZPipeline, ZStream}
import zio.test.*

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}

object ZIOLambdaZStreamsSuite extends ZIOSpecDefault:
  import LambdaTestSupport.*

  private class TrackedInput(bytes: Array[Byte]) extends ByteArrayInputStream(bytes):
    var closeCount             = 0
    override def close(): Unit = closeCount += 1

  private class TrackedOutput extends ByteArrayOutputStream:
    var closeCount             = 0
    override def close(): Unit = closeCount += 1

  override def spec = suite("ZIOLambdaZStreams")(
    test("prints the full JSON request and echoes it in the response") {
      val request = """{"name": "Zoë 🌍", "count": 2}"""

      ZIO.console.flatMap { console =>
        val lambda = new ZIOLambdaZStreams:
          type R = Unit
          override def layer = ZLayer.succeed(())

          override def apply(context: Context) =
            ZPipeline.fromFunction { (input: ZStream[Any, Nothing, Byte]) =>
              val json = input.via(ZPipeline.utf8Decode).runCollect.map(_.mkString)

              ZStream
                .fromZIO(json.tap(text => console.printLine(text)))
                .via(ZPipeline.utf8Encode)
            }

        for
          response <- ZIO.attempt(invokeLambda(lambda, request))
          printed  <- TestConsole.output
        yield assertTrue(printed == Vector(s"$request\n"), response == request)
      }
    },
    test("transforms bytes incrementally, flushes the response and closes both streams") {
      val lambda = new ZIOLambdaZStreams:
        type R = Unit
        override def layer = ZLayer.succeed(())

        override def apply(context: Context) =
          ZPipeline.map((byte: Byte) => (byte ^ 1).toByte)

      val bytes = Array.tabulate[Byte](ZStream.DefaultChunkSize * 3)(_.toByte)
      val input = new TrackedInput(bytes)

      var wroteBeforeReadingAllInput = false
      var flushedBeforeClose         = false

      val output = new TrackedOutput:
        override def write(bytes: Array[Byte], offset: Int, length: Int): Unit =
          wroteBeforeReadingAllInput ||= input.available() > 0
          super.write(bytes, offset, length)
        override def flush(): Unit = flushedBeforeClose = closeCount == 0

      lambda.handleRequest(input, output, new TestContext)

      assertTrue(
        wroteBeforeReadingAllInput,
        flushedBeforeClose,
        input.closeCount == 1,
        output.closeCount == 1,
        output.toByteArray.sameElements(bytes.map(byte => (byte ^ 1).toByte))
      )
    },
    test("propagates a pipeline failure and closes both streams") {
      val failure = new IOException("response failed")
      val lambda  = new ZIOLambdaZStreams:
        type R = Unit
        override def layer = ZLayer.succeed(())

        override def apply(context: Context) =
          ZPipeline.mapZIO { (byte: Byte) =>
            if byte == '!'.toByte then ZIO.fail(failure) else ZIO.succeed(byte)
          }

      val input  = new TrackedInput(Array('a'.toByte, '!'.toByte))
      val output = new TrackedOutput
      ZIO
        .attempt(lambda.handleRequest(input, output, new TestContext))
        .flip
        .map(error =>
          assertTrue(
            error == failure,
            input.closeCount == 1,
            output.closeCount == 1,
            output.toByteArray.sameElements(Array('a'.toByte))
          )
        )
    }
  ) @@ TestAspect.blocking
end ZIOLambdaZStreamsSuite
