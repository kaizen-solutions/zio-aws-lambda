import laika.ast.Image
import laika.ast.LengthUnit.px
import laika.ast.Path.Root
import laika.config.SyntaxHighlighting
import laika.helium.config.{ColorQuintet, Favicon, ImageLink, TextLink}
import laika.helium.Helium
import laika.theme.config.Color.hex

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
    githubWorkflowBuild := Seq(
      WorkflowStep
        .Sbt(List("test", "docs/mdoc"), name = Some("Build project and type-check documentation"))
    ),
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
  .aggregate(core, zstreams, circe, jsoniterScala, docs)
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

lazy val zstreams = project
  .in(file("zstreams"))
  .dependsOn(core % "compile->compile;test->test")
  .settings(testSettings)
  .settings(
    name                             := "zio-aws-lambda-zstreams",
    description                      := "ZIO Streams for AWS Lambda requests and responses.",
    libraryDependencies += "dev.zio" %% "zio-streams" % zioV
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

lazy val docs = project
  .in(file("zio-aws-lambda-docs"))
  .settings(
    publish / skip            := true,
    semanticdbEnabled         := false,
    mdocIn                    := (LocalRootProject / baseDirectory).value / "docs",
    mdocVariables             := Map("VERSION" -> version.value),
    Laika / sourceDirectories := Seq(mdocOut.value),
    // Prevents a race condition in CI where Laika does not wait for mdoc to finish
    Compile / runMain / clientSide := false,
    laikaExtensions ++= Seq(laika.format.Markdown.GitHubFlavor, SyntaxHighlighting),
    laikaTheme := {
      val logo       = Root / "assets" / "kaizen.png"
      val black      = hex("000000")
      val white      = hex("ffffff")
      val teal       = hex("2dd2be")
      val surface    = hex("111615")
      val foreground = hex("e0e6e5")

      Helium.defaults.site
        .themeColors(
          primary = teal,
          secondary = white,
          primaryMedium = hex("303c3a"),
          primaryLight = surface,
          text = foreground,
          background = black,
          bgGradient = (black, black)
        )
        .site
        .syntaxHighlightingColors(
          base = ColorQuintet(surface, hex("8da19f"), hex("a5b6b3"), foreground, white),
          wheel = ColorQuintet(hex("69b8b3"), teal, white, hex("b5e5cc"), hex("8ed3e9"))
        )
        .site
        .darkMode
        .disabled
        .site
        .removeFontResources(_.family != "IcoFont")
        .site
        .layout(
          contentWidth = px(920),
          navigationWidth = px(240),
          topBarHeight = px(76),
          defaultBlockSpacing = px(16),
          defaultLineHeight = 1.65
        )
        .site
        .topNavigationBar(
          homeLink = ImageLink.internal(
            Root / "README.md",
            Image.internal(logo, alt = Some("Kaizen Solutions docs home"))
          ),
          navLinks = homepage.value.toSeq.map(url => TextLink.external(url.toString, "GitHub"))
        )
        .site
        .favIcons(Favicon.internal(logo))
        .site
        .internalCSS(Root / "assets" / "kaizen.css")
        .build
    },
    laikaSite / target := (LocalRootProject / baseDirectory).value / "target" / "github-pages",
    laikaSite          := laikaSite.dependsOn(mdoc.toTask("")).value,
    libraryDependencies +=
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterScalaV
  )
  .dependsOn(core, zstreams, circe, jsoniterScala)
  .enablePlugins(MdocPlugin, LaikaPlugin)

addCommandAlias("lint", "; scalafmtAll; scalafixAll")
addCommandAlias("lintEnforce", "; scalafmtCheckAll; scalafixAll --check")
addCommandAlias("website", "docs/laikaSite")
