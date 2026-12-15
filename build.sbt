val scala3Version = "3.9.0"

lazy val root = project
  .in(file("."))
  .settings(
    name := "zio-aws-lambda",
    scalaVersion := scala3Version,
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio" % "2.1.28",
      "com.amazonaws" % "aws-lambda-java-core" % "1.4.1",
      "io.circe" %% "circe-jawn" % "0.14.16",
      "org.scalameta" %% "munit" % "1.3.6" % Test
    )
  )
