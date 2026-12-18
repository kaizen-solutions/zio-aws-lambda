package zio.aws.lambda

import zio.{RIO, Scope, ZIO}
import zio.stream.{ZPipeline, ZSink, ZStream}

import java.io.{InputStream, OutputStream}

abstract class ZIOLambdaZStreams extends ZIOLambda:

  def apply(context: Context): ZPipeline[R & Scope, Throwable, Byte, Byte]

  final override def apply(
      input: InputStream,
      output: OutputStream,
      context: Context
  ): RIO[R & Scope, Unit] =
    val closeStreams =
      ZIO.attemptBlocking(output.close()).ignoreLogged *>
        ZIO.attemptBlocking(input.close()).ignoreLogged

    val writeResponse = ZStream
      .fromInputStream(input)
      .via(apply(context))
      .run(ZSink.fromOutputStream(output))

    ZIO.addFinalizer(closeStreams) *> writeResponse *> ZIO.attemptBlockingInterrupt(output.flush())
