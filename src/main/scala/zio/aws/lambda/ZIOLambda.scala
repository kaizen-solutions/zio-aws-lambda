package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import io.circe.*
import io.circe.syntax.*
import org.crac
import zio.*

import java.io.{InputStream, OutputStream}
import java.util.concurrent.TimeoutException
import scala.util.control.NonFatal

final case class Invocation[+Event](event: Event, context: Context)

/** Builds `layer` once per instance, during Lambda's init phase, and gives each invocation a fresh
  * `Scope`. ZIO's shutdown hook releases the layer when the JVM exits cleanly.
  */
abstract class ZIOLambda[Event: Decoder, Result: Encoder] extends aws.RequestStreamHandler:

  type R

  /** Define this with `def`. A subclass `val` is still `null` while this constructor runs, which
    * delays building the layer until the first checkpoint or invocation.
    */
  def layer: TaskLayer[R]

  /** Runs in a fresh scope before CRaC takes a snapshot. Failure aborts the checkpoint. */
  def beforeCheckpoint: RIO[R & Scope, Unit] = ZIO.unit

  /** Runs in a fresh scope after each CRaC restore. Failure propagates to the runtime. */
  def afterRestore: RIO[R & Scope, Unit] = ZIO.unit

  def handler(invocation: Invocation[Event]): ZIO[R & Scope, Throwable, Option[Result]]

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
            |Deferring initialization until the first checkpoint or invocation.
            |To fix, try replacing any `val`s in `$name` with `def`s.""".stripMargin
      )
      None

  private def runtime = eagerRuntime.getOrElse(deferredRuntime)

  // CRaC keeps only a weak reference. Retain the adapter for the handler's lifetime.
  private[lambda] final val cracResource: crac.Resource = new crac.Resource:
    inline private def runHook(hook: RIO[R & Scope, Unit]): Unit =
      Unsafe.unsafely(runtime.unsafe.run(ZIO.scoped[R](hook)).getOrThrow())

    override def beforeCheckpoint(context: crac.Context[? <: crac.Resource]): Unit =
      runHook(ZIOLambda.this.beforeCheckpoint)

    override def afterRestore(context: crac.Context[? <: crac.Resource]): Unit =
      runHook(ZIOLambda.this.afterRestore)

  crac.Core.getGlobalContext().register(cracResource)

  final override def handleRequest(
      input: InputStream,
      output: OutputStream,
      runtimeContext: aws.Context
  ): Unit =
    val event     = LambdaJson.read(input).as[Event].fold(throw _, identity)
    val remaining = runtimeContext.getRemainingTimeInMillis().toLong

    def timedOut =
      new TimeoutException(s"Invocation timed out after ${remaining}ms")

    if remaining <= 0 then throw timedOut

    val run = ZIO
      .scoped[R](handler(Invocation(event, Context.fromJava(runtimeContext))))
      .timeoutFail(timedOut)(Duration.fromMillis(remaining))

    Unsafe.unsafely(runtime.unsafe.run(run).getOrThrow()).foreach { value =>
      LambdaJson.write(value.asJson, output)
    }
end ZIOLambda

object ZIOLambda:

  trait Simple[Event, Result] extends ZIOLambda[Event, Result]:
    type R: Tag

    def apply(event: Event, context: Context, dependencies: R): RIO[Scope, Option[Result]]

    final def handler(invocation: Invocation[Event]): RIO[R & Scope, Option[Result]] =
      ZIO.serviceWithZIO[R](apply(invocation.event, invocation.context, _))
