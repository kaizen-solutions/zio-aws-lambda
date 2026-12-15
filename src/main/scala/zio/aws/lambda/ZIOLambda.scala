package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import io.circe.*
import io.circe.syntax.*
import zio.*

import java.io.{FilterInputStream, InputStream, OutputStream, OutputStreamWriter}
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeoutException
import scala.util.control.NonFatal

final case class Invocation[+Event](event: Event, context: Context)

/** Builds `layer` once per instance, during Lambda's init phase, and gives each invocation a fresh
  * `Scope`. As in Feral, nothing releases the layer explicitly. ZIO's JVM shutdown hook releases it
  * if the JVM exits cleanly.
  */
abstract class ZIOLambda[Event: Decoder, Result: Encoder] extends aws.RequestStreamHandler:

  /** The services that `layer` provides to `handler`. */
  type R

  /** Define this with `def`, not `val`. A subclass `val` is still `null` while this constructor
    * runs, which delays building the layer until the first invocation.
    */
  def layer: TaskLayer[R]

  def handler(invocation: Invocation[Event]): ZIO[R & Scope, Throwable, Option[Result]]

  // As in Feral, build during startup if the subclass allows it, otherwise on the first invocation.
  private lazy val deferredRuntime = Unsafe.unsafely(Runtime.unsafe.fromLayer(layer))

  private val eagerRuntime: Option[Runtime[R]] =
    val eager =
      try layer
      catch case NonFatal(_) => null
    if eager ne null then Some(Unsafe.unsafely(Runtime.unsafe.fromLayer(eager)))
    else
      val name = getClass().getSimpleName()
      java.lang.System.err.println(
        s"""|There was an error initializing `$name` during startup.
            |Falling back to initialize-during-first-invocation strategy.
            |To fix, try replacing any `val`s in `$name` with `def`s.""".stripMargin
      )
      None

  private def runtime = eagerRuntime.getOrElse(deferredRuntime)

  final override def handleRequest(
      input: InputStream,
      output: OutputStream,
      runtimeContext: aws.Context
  ): Unit =
    // Jawn closes its channel. Lambda owns the underlying stream.
    val channel = Channels.newChannel(new FilterInputStream(input):
      override def close(): Unit = ())

    val event     = jawn.decodeChannel[Event](channel).fold(throw _, identity)
    val remaining = runtimeContext.getRemainingTimeInMillis().toLong

    def timedOut =
      new TimeoutException(s"Invocation timed out after ${remaining}ms")

    if remaining <= 0 then throw timedOut

    val run = ZIO
      .scoped[R](handler(Invocation(event, Context.fromJava(runtimeContext))))
      .timeoutFail(timedOut)(Duration.fromMillis(remaining))

    Unsafe.unsafely(runtime.unsafe.run(run).getOrThrow()).foreach { value =>
      val writer = new OutputStreamWriter(output, UTF_8)
      Printer.noSpaces.unsafePrintToAppendable(value.asJson, writer)
      writer.flush()
    }
end ZIOLambda

object ZIOLambda:

  // A trait, not a class: the compiler supplies `Tag[Init]` in the class that sets `Init`.
  trait Simple[Event, Result] extends ZIOLambda[Event, Result]:
    type R: Tag

    def apply(event: Event, context: Context, dependencies: R): RIO[Scope, Option[Result]]

    final def handler(invocation: Invocation[Event]): RIO[R & Scope, Option[Result]] =
      ZIO.serviceWithZIO[R](apply(invocation.event, invocation.context, _))
