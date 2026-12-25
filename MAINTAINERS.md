# Who looks after KiteTorrent

| Who | For |
|---|---|
| [yuroyami](https://github.com/yuroyami) | everything: the code, cryptography, the Android and iOS parts, what is taken from libtorrent, releases, reports of vulnerabilities |

That is one person, in their free time. Nobody else can stand in for them today, and whoever depends on this library should know that. If you know one of these parts well and want to look after it, say so in an issue.

## What you can expect

- Bugs and questions go to [Issues](https://github.com/yuroyami/KiteTorrent/issues). There is no promise of an answer by some day, and no paid support.
- Vulnerabilities go to [SECURITY.md](SECURITY.md), which has aims for how long it takes.
- Before the first release only the newest commit is looked after, and after it the newest version.

## How things are decided

- The maintainer decides. Whoever wants something else says why in the issue, and the reason for a decision is written there too.
- What changes the public API, a default, a dependency, the license, or what a stranger can make the library do has an issue first.
- [CODEOWNERS](.github/CODEOWNERS) asks the maintainer to review every pull request.
- With a second maintainer, a release, and a change to cryptography or to the workflows, need the approval of both. With one, the release workflow still waits for an approval by hand, so that a tag alone publishes nothing.

## Handing it over

[RELEASING.md](RELEASING.md) is written so that somebody who has never released it can. Whoever takes over needs:

1. the role of an owner of the repository, and the approval for its environment `maven-central`
2. a user of their own for the namespace `io.github.yuroyami` in the Central Portal, or a new namespace, which is a new artifact for everybody who uses the library
3. a signing key of their own, whose public half is sent to a key server. Do not hand over a private key.
4. to take the old key and token out of the environment, and to change the table above, `CODEOWNERS` and the POM in `library.module-template.yaml`

If the maintainer cannot be reached any more, the license allows anybody to go on under another name.
