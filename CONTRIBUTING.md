# Build the documentation website

Install JDK 21 and an sbt launcher. From the repository root, run this command.

```sh
sbt 'docs/laikaSite'
```

Open `target/github-pages/index.html` in your browser. The build runs mdoc to check the Scala examples in [the documentation source](docs/README.md), then Laika generates the HTML. Rerun the command after editing the Markdown or theme assets in `docs/`.

## Publish to GitHub Pages

The [documentation workflow](.github/workflows/pages.yml) builds and deploys the site when you push a release tag matching `v*`.

Set the repository’s Pages source to **GitHub Actions**. If the `github-pages` environment restricts deployments by branch or tag, allow tags matching `v*`.
