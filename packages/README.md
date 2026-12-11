# Dockside npm packages

| Package | What it is |
|---|---|
| [`dockside-mcp`](mcp) | Connects Claude and other AI agents to the Dockside plugin. |
| [`dockside-preview`](preview) | `preview(<Component />)`: show a component on its own from the IDE. |

## Releasing

Each package is released on its own, with [release-it](https://github.com/release-it/release-it). The version
and the changelog come from [Conventional Commits](https://www.conventionalcommits.org/) that touch the
package's folder, scoped by package:

```
feat(mcp): find the project from DOCKSIDE_PROJECT
fix(preview): keep the frame width after a reload
```

`feat` raises the minor version, `fix` the patch version, and `feat!` or a `BREAKING CHANGE:` footer the major
version (the minor one before 1.0). Commits in other forms aren't counted.

In the package's folder (`packages/mcp` or `packages/preview`):

| Script | What it does |
|---|---|
| `npm run release:dry` | Shows the next version and its changelog. Changes nothing. |
| `npm run release` | Checks and tests, raises the version, writes `CHANGELOG.md`, commits and tags (`dockside-mcp@1.2.0`), and pushes both. |

Nothing is published from your machine. The tag starts a workflow (`.github/workflows/github-packages.yml`) that
publishes the version to npm with trusted publishing: npm trusts that workflow of this repository (each package's
settings on npmjs.com name it), so no npm token or `npm login` is needed, and npm shows where each version was
built (provenance). The same run makes the version's GitHub release and publishes it to GitHub Packages as
`@<owner>/dockside-mcp` and `@<owner>/dockside-preview`, so the repository lists them. npm stays the place to
install from: GitHub's registry needs a token even to install.

The workflow's file name is part of npm's trust: renaming it needs the packages' trusted publisher set again.
