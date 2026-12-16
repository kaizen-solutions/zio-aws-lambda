val scala3Version = "3.9.0"

lazy val root = project
  .in(file("."))
  .settings(
    name         := "zio-aws-lambda",
    scalaVersion := scala3Version,
    libraryDependencies ++= {
      val zioV = "2.1.28"
      Seq(
        "dev.zio"      %% "zio"                  % zioV,
        "dev.zio"      %% "zio-test"             % zioV % Test,
        "dev.zio"      %% "zio-test-sbt"         % zioV % Test,
        "com.amazonaws" % "aws-lambda-java-core" % "1.4.1",
        "org.crac"      % "crac"                 % "1.5.0",
        "io.circe"     %% "circe-jawn"           % "0.14.17"
      )
    },
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")
  )
