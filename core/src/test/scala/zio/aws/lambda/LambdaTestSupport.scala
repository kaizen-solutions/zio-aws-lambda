package zio.aws.lambda

import com.amazonaws.services.lambda.runtime as aws

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets.UTF_8

private[lambda] object LambdaTestSupport:
  class TestContext extends aws.Context:
    override def getAwsRequestId()                     = "req-1"
    override def getLogGroupName()                     = "group"
    override def getLogStreamName()                    = "stream"
    override def getFunctionName()                     = "function"
    override def getFunctionVersion()                  = "42"
    override def getInvokedFunctionArn()               = "arn"
    override def getMemoryLimitInMB()                  = 512
    override def getIdentity(): aws.CognitoIdentity    = null
    override def getClientContext(): aws.ClientContext = null
    override def getRemainingTimeInMillis()            = 10000
    override def getLogger(): aws.LambdaLogger         = null

  def invokeLambda(
      lambda: aws.RequestStreamHandler,
      input: String,
      context: aws.Context = new TestContext,
      output: ByteArrayOutputStream = new ByteArrayOutputStream()
  ): String =
    lambda.handleRequest(
      new ByteArrayInputStream(input.getBytes(UTF_8)),
      output,
      context
    )
    output.toString(UTF_8)
