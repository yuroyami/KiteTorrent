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
  durable evidence. `evidence.py` keeps the reports of one run with a manifest.
- `libtorrent-ref/` is untracked. Only compare against the archive that
  [PROVENANCE.md](PROVENANCE.md) names, and check it with `licenses.py --upstream`.
  Comparisons from before that cannot be reproduced.
- The x64 simulator tests cannot run on an Apple silicon host; only the x64
  frameworks link there. A missing x64 result is the host, not a failure. See #54.
