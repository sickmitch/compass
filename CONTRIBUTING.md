# Contributing to Compass

Bug reports, fixes, documentation and new features are welcome.

## Before you write code

- Search the [issues](https://github.com/sickmitch/compass/issues) first. Open one before starting a large
  change, so that the approach can be agreed on.
- Read the [architecture](docs/architecture.md) and the [ADRs](docs/adr/) for the area you want to change.
  A significant architectural change needs a new ADR.
- Never include credentials, signing material, private configuration or real location traces in an issue
  or a commit.

## Make a change

1. Fork the repository and create a branch from `main`.
2. Keep the change focused, and update the affected tests and documentation with it.
3. Use [Conventional Commits](https://www.conventionalcommits.org/), for example `fix(android): ...`.
   Add backend changes that users notice to the Unreleased section of the
   [backend changelog](CHANGELOG.backend.md). Do not change version numbers.
4. Run the checks for what you changed: [backend](README.md#local-validation) or [Android](docs/android.md).
5. Open a pull request to `main`. Say what changes, why, and which checks you ran.

A pull request can merge when its required checks pass and its review threads are resolved.

## License of your contribution

Compass is licensed under [AGPL-3.0-only](LICENSE), and so is what you contribute.

You also need to accept the [contributor license agreement](CLA.md). You keep the copyright on your work.
The agreement lets the maintainer also publish it under other licenses, for example in an app store version
that includes proprietary components. It also commits the maintainer to keep every contribution
that Compass includes available under an open-source license.

**The agreement is still a draft.** Pull requests from other contributors can be reviewed, but
they cannot merge until the final version is published and accepted.

## Code from other projects

Say in the pull request where any code, data or asset that you did not write comes from, and under which license.
The license must allow use in an AGPL-3.0-only project. It must also allow the other licenses that
the agreement permits, so code under GPL or AGPL from other projects usually cannot be accepted.
Keep the original copyright and license notices.
