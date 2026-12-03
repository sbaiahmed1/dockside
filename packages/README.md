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
| `npm run release:prepare` | Checks and tests, raises the version, writes `CHANGELOG.md`, commits and tags (`dockside-mcp@1.2.0`). Doesn't publish. |
| `npm run release:publish` | Publishes the version prepared above to npm. Refuses unless the current commit is that release. |
| `npm run release` | Both at once. |

The first release keeps the version in `package.json` (0.1.0): `npm run release:prepare -- --no-increment`.

Publishing needs `npm login` as the packages' owner (and your two-factor code). The release commit and
its tag are pushed to GitHub, where a workflow (`.github/workflows/github-packages.yml`) publishes the same
version to GitHub Packages as `@<owner>/dockside-mcp` and `@<owner>/dockside-preview`, so the repository
lists them. npm stays the place to install from: GitHub's registry needs a token even to install.

The script names start with `release:` on purpose: npm runs scripts called `prepare` and `publish` by itself
(on install, and after `npm publish`).
