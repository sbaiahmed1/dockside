# Dockside npm packages

| Package | What it is |
|---|---|
| [`dockside-mcp`](mcp) | Connects Claude and other AI agents to the Dockside plugin. |
| [`dockside-preview`](preview) | `preview(<Component />)`: show a component on its own from the IDE. |

## Releasing

Every Dockside package is released at once, at one version: push a branch named after it,

```
git push origin HEAD:release/0.5.0
```

and the release workflow (`.github/workflows/release.yml`) releases the JetBrains plugin, `dockside-mcp`,
`dockside-preview` and the VS Code extension at 0.5.0. For each package it raises the version, writes
`CHANGELOG.md` with [release-it](https://github.com/release-it/release-it) from the
[Conventional Commits](https://www.conventionalcommits.org/) that touch its folder, commits and tags
(`dockside-mcp@0.5.0`), after its checks and tests pass. Then it builds the plugin and the extension, and once both
builds pass it publishes everything: npm, the VS Code Marketplace and the JetBrains Marketplace. A package with no
changes is released too, so the versions stay aligned. Pushing the branch again continues a release that stopped.

To try a version without releasing it: Actions › Release › Run workflow, with the version. It prepares the release
and pushes nothing.

Write commits scoped by package, so they land in the right changelog:

```
feat(mcp): find the project from DOCKSIDE_PROJECT
fix(preview): keep the frame width after a reload
```

| Script (in `packages/mcp` or `packages/preview`) | What it does |
|---|---|
| `npm run release:dry` | Shows what release-it would write. Changes nothing. |
| `npm run release` | Releases this package alone, at the version its commits give, and pushes the tag. |

Nothing is published from your machine. npm takes each version from a workflow
(`.github/workflows/github-packages.yml`) with trusted publishing: npm trusts that workflow of this repository
(each package's settings on npmjs.com name it), so no npm token or `npm login` is needed, and npm shows where each
version was built (provenance). The same run makes the version's GitHub release and publishes it to GitHub
Packages as `@<owner>/dockside-mcp` and `@<owner>/dockside-preview`, so the repository lists them. npm stays the
place to install from: GitHub's registry needs a token even to install.

The workflow's file name is part of npm's trust: renaming it needs the packages' trusted publisher set again.
