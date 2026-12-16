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
  .settings(
    name        := "zio-aws-lambda",
    description := "Write AWS Lambda handlers in Scala 3 with ZIO.",
    libraryDependencies ++= {
      val zioV = "2.1.28"
      Seq(
        "dev.zio"                               %% "zio"                  % zioV,
        "dev.zio"                               %% "zio-test"             % zioV % Test,
        "dev.zio"                               %% "zio-test-sbt"         % zioV % Test,
        "com.amazonaws"                          % "aws-lambda-java-core" % "1.4.1",
        "org.crac"                               % "crac"                 % "1.5.0",
        "io.circe"                              %% "circe-core"           % "0.14.17",
        "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-circe" % "2.45.0"
      )
    },
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")
  )
