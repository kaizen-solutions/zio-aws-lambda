inThisBuild(
  Seq(
    scalaVersion     := "3.9.0",
    versionScheme    := Some("early-semver"),
    organization     := "io.kaizen-solutions",
    organizationName := "kaizen-solutions",
    homepage         := Some(uri("https://github.com/kaizen-solutions/zio-aws-lambda")),
    licenses         := List("MIT" -> uri("https://opensource.org/licenses/MIT")),
    developers       := List(
      Developer(
        "calvinlfer",
        "Calvin Fernandes",
        "cal@kaizen-solutions.io",
        uri("https://www.kaizen-solutions.io")
      )
    ),
    githubWorkflowJavaVersions       := List(JavaSpec.temurin("21"), JavaSpec.temurin("25")),
    githubWorkflowPublishJavaVersion := JavaSpec.temurin("21"),
    // ci-release runs clean before publishing, so there's no need to transfer build outputs.
    githubWorkflowArtifactUpload := false,
    githubWorkflowIncludeClean   := false,
    githubWorkflowTargetTags ++= Seq("v*"),
    githubWorkflowPublishTargetBranches := Seq(
      RefPredicate.StartsWith(Ref.Tag("v")),
      RefPredicate.Equals(Ref.Branch("main"))
    ),
    githubWorkflowPublish := Seq(
      WorkflowStep.Sbt(
        commands = List("ci-release"),
        name = Some("Publish project"),
        env = Map(
          "PGP_PASSPHRASE"    -> "${{ secrets.PGP_PASSPHRASE }}",
          "PGP_SECRET"        -> "${{ secrets.PGP_SECRET }}",
          "SONATYPE_PASSWORD" -> "${{ secrets.SONATYPE_PASSWORD }}",
          "SONATYPE_USERNAME" -> "${{ secrets.SONATYPE_USERNAME }}"
        )
      )
    )
  )
)

lazy val root = project
  .in(file("."))
  .aggregate(core, circe, jsoniterScala)
  .settings(
    name           := "zio-aws-lambda",
    publish / skip := true
  )

lazy val zioV           = "2.1.28"
lazy val jsoniterScalaV = "2.45.0"

lazy val testSettings = Seq(
  libraryDependencies ++= Seq(
    "dev.zio" %% "zio-test"     % zioV % Test,
    "dev.zio" %% "zio-test-sbt" % zioV % Test
  ),
  testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")
)

lazy val core = project
  .in(file("core"))
  .settings(testSettings)
  .settings(
    name        := "zio-aws-lambda-core",
    description := "Write AWS Lambda handlers in Scala 3 with ZIO.",
    libraryDependencies ++= Seq(
      "dev.zio"      %% "zio"                  % zioV,
      "com.amazonaws" % "aws-lambda-java-core" % "1.4.1",
      "org.crac"      % "crac"                 % "1.5.0"
    )
  )

lazy val circe = project
  .in(file("circe"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(testSettings)
  .settings(
    name        := "zio-aws-lambda-circe",
    description := "Circe codecs for ZIO AWS Lambda handlers.",
    libraryDependencies ++= Seq(
      "io.circe"                              %% "circe-core"           % "0.14.17",
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-circe" % jsoniterScalaV
    )
  )

lazy val jsoniterScala = project
  .in(file("jsoniter-scala"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(testSettings)
  .settings(
    name        := "zio-aws-lambda-jsoniter-scala",
    description := "Jsoniter-Scala codecs for ZIO AWS Lambda handlers.",
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core"   % jsoniterScalaV,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterScalaV % Test
    )
  )

addCommandAlias("lint", "; scalafmtAll; scalafixAll")
addCommandAlias("lintEnforce", "; scalafmtCheckAll; scalafixAll --check")
