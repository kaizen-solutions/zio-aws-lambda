package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import org.crac
import zio.*

import java.io.{InputStream, OutputStream}
import java.util.concurrent.TimeoutException
import scala.util.control.NonFatal

abstract class ZIOLambda extends aws.RequestStreamHandler:

  type R

  // Use `def` because a subclass `val` is still null during base construction.
  def layer: TaskLayer[R]

  // The implementor of this function is responsible for the lifecycle of the InputStream and OutputStream
  def apply(
      input: InputStream,
      output: OutputStream,
      context: Context
  ): RIO[R & Scope, Unit]

  def beforeCheckpoint: RIO[R & Scope, Unit] = ZIO.unit

  def afterRestore: RIO[R & Scope, Unit] = ZIO.unit

  private lazy val deferredRuntime = Unsafe.unsafely(Runtime.unsafe.fromLayer(layer))

  private val eagerRuntime: Option[Runtime[R]] =
    val eager =
      try layer
      catch case NonFatal(_) => null
    if eager ne null then Option(Unsafe.unsafely(Runtime.unsafe.fromLayer(eager)))
    else
      val name = getClass().getSimpleName()
      java.lang.System.err.println(
        s"""|There was an error initializing `$name` during startup.
            |Deferring initialization until the first checkpoint or invocation.
            |To fix, try replacing any `val`s in `$name` with `def`s.""".stripMargin
      )
      None

  private def runtime: Runtime[R] = eagerRuntime.getOrElse(deferredRuntime)

  // CRaC holds only a weak reference to registered resources.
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
    val remaining = runtimeContext.getRemainingTimeInMillis().toLong

    def timedOut = new TimeoutException(s"Invocation timed out after ${remaining}ms")

    if remaining <= 0 then throw timedOut
    else
      val effect =
        ZIO.scoped:
          apply(input, output, Context.fromJava(runtimeContext))
            .timeoutFail(timedOut)(Duration.fromMillis(remaining))

      Unsafe.unsafely:
        runtime.unsafe
          .run(effect)
          .getOrThrow()
end ZIOLambda
