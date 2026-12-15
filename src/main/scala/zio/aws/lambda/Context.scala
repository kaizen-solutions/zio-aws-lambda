/*
 * Copyright 2021 Typelevel
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from Feral's Context and ContextPlatform for ZIO.
 */
package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws
import io.circe.{jawn, JsonObject}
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
    val env    = Option(context.getEnvironment())
      .fold(Map.empty[String, String])(_.asScala.toMap)
    val custom =
      Option(context.getCustom()).iterator.flatMap(_.asScala).flatMap { case (key, value) =>
        Option(value).flatMap(jawn.parse(_).toOption).map(key -> _)
      }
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
end Context
