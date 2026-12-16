package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import io.circe.JsonObject
import zio.{Duration, UIO, ZIO}

import scala.jdk.CollectionConverters.*

final case class Context(
    functionName: String,
    functionVersion: String,
    invokedFunctionArn: String,
    memoryLimitInMB: Int,
    awsRequestId: String,
    logGroupName: String,
    logStreamName: String,
    identity: Option[CognitoIdentity],
    clientContext: Option[ClientContext],
    remainingTime: UIO[Duration]
)

final case class CognitoIdentity(identityId: String, identityPoolId: String)

final case class ClientContext(
    client: ClientContextClient,
    env: ClientContextEnv,
    custom: JsonObject
)

final case class ClientContextClient(
    installationId: String,
    appTitle: String,
    appVersionName: String,
    appVersionCode: String,
    appPackageName: String
)

final case class ClientContextEnv(
    platformVersion: String,
    platform: String,
    make: String,
    model: String,
    locale: String
)

object Context:
  def fromJava(context: aws.Context): Context =
    Context(
      context.getFunctionName(),
      context.getFunctionVersion(),
      context.getInvokedFunctionArn(),
      context.getMemoryLimitInMB(),
      context.getAwsRequestId(),
      context.getLogGroupName(),
      context.getLogStreamName(),
      Option(context.getIdentity()).map { id =>
        CognitoIdentity(id.getIdentityId(), id.getIdentityPoolId())
      },
      Option(context.getClientContext()).map(fromClientContext),
      ZIO.succeed(
        Duration.fromMillis(context.getRemainingTimeInMillis().toLong)
      )
    )

  private def fromClientContext(context: aws.ClientContext): ClientContext =
    val client = Option(context.getClient())

    val env = Option(context.getEnvironment())
      .fold(Map.empty[String, String])(_.asScala.toMap)

    val custom =
      Option(context.getCustom()).iterator
        .flatMap(_.asScala)
        .flatMap: (key, value) =>
          Option(value)
            .flatMap(LambdaJson.parseAsJson)
            .map(key -> _)

    ClientContext(
      ClientContextClient(
        client.fold("")(_.getInstallationId()),
        client.fold("")(_.getAppTitle()),
        client.fold("")(_.getAppVersionName()),
        client.fold("")(_.getAppVersionCode()),
        client.fold("")(_.getAppPackageName())
      ),
      ClientContextEnv(
        env.getOrElse("platformVersion", ""),
        env.getOrElse("platform", ""),
        env.getOrElse("make", ""),
        env.getOrElse("model", ""),
        env.getOrElse("locale", "")
      ),
      JsonObject.fromIterable(custom.toList)
    )
  end fromClientContext
end Context
