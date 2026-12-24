# KiteTorrent

Pure Kotlin Multiplatform BitTorrent engine. Two modules: `kitetorrent` is the
stdlib-only core, `kitetorrent-session` adds coroutines, sockets and disk. The
build uses the Kotlin Toolchain (`./kotlin`), not Gradle.

Open work is in GitHub Issues, grouped by `plan:` labels. Read the tracking issue
of a plan before starting anything inside it.

The build and test commands are in [CONTRIBUTING.md](CONTRIBUTING.md).

## Gotchas

Things that cost someone time already.

- Everything under `build/` is ignored and overwritten by the next task. A number
  read from a generated report today may be gone tomorrow, so never cite one as
  durable evidence. See #85.
- `libtorrent-ref/` is untracked, has no version-control metadata of its own and
  no recorded upstream revision. A comparison against it is valid for the copy on
  that machine and cannot be reproduced from a commit. Do not call it pinned. See
  #85.
- The x64 simulator tests cannot run on an Apple silicon host; only the x64
  frameworks link there. A missing x64 result is the host, not a failure. See #54.
