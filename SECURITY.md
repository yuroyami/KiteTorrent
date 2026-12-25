# Security

KiteTorrent reads what strangers send: torrent files, magnet links, peers, trackers, DHT nodes, web seeds and proxies. If one of them can do more with it than it should, please say so in private first.

## Reporting

Use [Report a vulnerability](https://github.com/yuroyami/KiteTorrent/security/advisories/new). Only you and the maintainers see it. Please do not open an issue, and do not attach a torrent, magnet link or log that says what somebody downloads.

What helps:

- the version or commit, and the target
- what the attacker controls, and what they get
- the smallest input or program that shows it, made up and not taken from a real swarm

Try it on your own machines only, not on public swarms, trackers or DHT nodes.

## What happens then

One person maintains this in their free time, so these are aims and not promises:

| | Within |
|---|---|
| An answer that a human has read it | 7 days |
| Whether it is one, and how bad | 14 days |
| A fix, or a plan with a date | 90 days |

The fix comes with a test, in a new version and with an advisory that names you if you like. After 90 days, or once a fix is out, you are free to publish, and please say so before that if you want to do it earlier.

## Versions

There is no release yet. From the first one on, the newest version gets fixes. Older ones do not.

## What counts

- Code that runs, or files that are read or written outside of the folder for downloads
- A crash, a hang, or memory, disk or sockets without a limit because of what a stranger sends
- Data that is accepted although its hash is wrong
- An address, a name or traffic that goes around the proxy, or that shows who somebody is although `ANONYMOUS_MODE` is on
- A request to a private address because a stranger has named it

BitTorrent itself shows your address to a swarm, uses SHA-1 in v1 torrents, and its message stream encryption is no protection from anybody who tries. Those are not vulnerabilities of this library. [About](docs/about.md) lists the limits that we know of.

## What we check

`security.yml` asks [OSV](https://osv.dev) each week, and for each change, for known vulnerabilities in the libraries that the build downloads, and `release.yml` asks again before it uploads anything. `dependencies.sha256` has the hashes of all downloads. It does not ask about the JDK and the compilers, which come with the toolchain. Nothing is released while the scan finds something, or while a report that is serious and confirmed is open.
