# About KiteTorrent

**A pure-Kotlin BitTorrent engine.** KiteTorrent is a Kotlin Multiplatform reimplementation of [libtorrent](https://github.com/arvidn/libtorrent) (Rasterbar): no JNI, no cinterop, no native blob. One Kotlin codebase handles bencoding, hashing, `.torrent` and magnet parsing, the wire protocol, the piece picker, the DHT, trackers, and the live download and seed session. It runs on Android, iOS and Kotlin/JVM, and the pure core also on Kotlin/JS.

## How it is put together

The protocol stack is written in Kotlin and runs as the same `.kt` everywhere Kotlin runs. There is no native binary to build per platform and no bridge layer to keep in sync.

BitTorrent is networking, concurrency and disk I/O, and there is no stdlib-only way to open a socket. So the library splits along that line:

- **`:kitetorrent`** is the pure core: bencoding, crypto, `.torrent` parsing, the wire-protocol codec, the piece picker, the DHT data structures, settings, alerts. Its only dependency is `kotlin-stdlib`, and it targets Android, iOS, Kotlin/JVM and Kotlin/JS.
- **`:kitetorrent-session`** is the live engine: the session loop, sockets, disk, trackers, the DHT node, and µTP. It is built on `kotlinx.coroutines`, `ktor-network`, and `kotlinx-io`, and targets Android, iOS and Kotlin/JVM. There is no Kotlin/JS target here, because browsers have no raw TCP/UDP sockets.

The core never pretends to do something it cannot. See [Platform support](platforms.md) for the full matrix.

## Current status

KiteTorrent is **pre-1.0** and actively developed. It **downloads, seeds, and starts from magnet links, end-to-end.** **[What works](status.md)** lists each capability with the tests that show it. Some of them run whole engines over real sockets:

- A TCP download from a seeder
- Two KiteTorrent engines exchanging a torrent, in plaintext and with MSE forced, then doing it again entirely over µTP
- A `ut_metadata` magnet metadata fetch, and a full magnet download between two engines
- A v2-only torrent exchanged between two engines
- SOCKS4, SOCKS5, SOCKS5-over-UDP and HTTP-CONNECT proxy runs, including a tunnelled tracker announce
- A real-file `FileDiskIo` round-trip
- Adversarial runs against a scripted peer that *withholds* blocks, proving the end-game duplication, `cancel`, and snubbing machinery recover

Correctness is checked against published reference data:

- **FIPS vectors** for SHA-1/256/512
- **RFC 8032** for ed25519
- **Real torrent files**, with info-hashes cross-checked against an independent implementation
- **BEP golden bytes** for the DHT, ut_pex, and the UDP tracker

!!! note "What end-to-end means here"
    Two engines, started cold, can hand a torrent to each other over real sockets and verify every piece against its hash. That holds for both TCP and µTP, and for both `.torrent` and magnet starts. These are local runs. The workflow that runs the test suites on push cannot start at the moment.

## Current limits

What you should know before you build against it. [Platform support](platforms.md#what-libtorrent-has-and-kitetorrent-does-not) has the features that are missing altogether.

- **No threaded disk cache.** `DiskIo` is a suspending interface and `FileDiskIo` writes straight through to the file handle. There is no batching and no write-back cache.
- **Fewer alerts than libtorrent.** [All that there are](alerts.md) are sent, but libtorrent has more.
- **CI does not run.** There are workflows for all targets, but the account cannot start any at the moment. So there is no public record of a test run yet, and what these pages say comes from runs on the machines of those who work on it.
- **`progress()` counts pieces, not bytes.** The last piece of a torrent is usually smaller than the others, and counts the same.

## Reporting bugs

If a download stalls, a torrent fails to parse, or a peer interaction misbehaves, [open an issue](https://github.com/yuroyami/KiteTorrent/issues). Say what you did, the engine settings, and the alerts that you saw. Leave out the torrent file, the magnet link, names, hashes and addresses: an issue is public, and they say what somebody downloads. If it only happens with one torrent, describe it, for example its size, the number of files and whether it is v1 or v2.

If somebody else could use the problem against a user, [report it in private](https://github.com/yuroyami/KiteTorrent/security/advisories/new). [SECURITY.md](https://github.com/yuroyami/KiteTorrent/blob/main/SECURITY.md) says what counts and what happens then.

## Contributing

Contributions are welcome. [CONTRIBUTING.md](https://github.com/yuroyami/KiteTorrent/blob/main/CONTRIBUTING.md) says how to build, test and propose a change, and [MAINTAINERS.md](https://github.com/yuroyami/KiteTorrent/blob/main/MAINTAINERS.md) who decides. The [API reference](https://yuroyami.github.io/KiteTorrent/api/) is the place to confirm a signature before you build against it.

## License and credits

KiteTorrent is a derivative work of **libtorrent** by Arvid Norberg and contributors, distributed under the **BSD-3-Clause** license. Each source file names the files of libtorrent that it follows and their authors, and [PROVENANCE.md](https://github.com/yuroyami/KiteTorrent/blob/main/PROVENANCE.md) lists them all. The Kotlin code and the architecture around it use the same BSD-3-Clause terms.

This is an independent reimplementation. It is not affiliated with or endorsed by the libtorrent project.

## Acknowledgements

- **libtorrent** by Arvid Norberg and contributors: the reference implementation, in version 2.0.12
- **The BEP authors**: the BitTorrent Enhancement Proposals that define the protocol and its extensions
- **The FIPS and RFC 8032 test vectors**, and the BEP golden bytes, that let this project check itself against published results
