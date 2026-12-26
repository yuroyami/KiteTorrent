# What works, and how that is known

<!-- .github/scripts/status.py writes this page from status.txt. Change that one. -->

Each line names the tests that show it. A check in CI fails if one of them is gone or does not pass.

- **Alone** has tests without the network. Those for files do use real files.
- **Together** has tests in which it works over real sockets on one machine, most of them with whole engines.
- **Hostile input** has tests with wrong and malicious input. *Fuzzed* means that a program also makes up such input, guided by the code that it reaches.

These tests run on Kotlin/JVM, except for `FullDiskTest`, which is for iOS, and `DocumentDiskIoTest`, which is for Android. [Platform support](platforms.md#how-each-target-is-tested) says what has been run on the other targets. No test talks to the public network.

## The core

| | Alone | Together | Hostile input | What is missing |
|---|---|---|---|---|
| Bencoding | `BencodeTest`, `BencodeKeyTest` | no | fuzzed, `BdecodeLimitsTest` |  |
| SHA-1, SHA-256 and SHA-512 | `CoreFoundationTest`, `Sha512Test` | no | no | Not hardened: the time it takes is not promised to say nothing. |
| Ed25519, RC4 and Diffie-Hellman | `Ed25519Test`, `Rc4Test`, `DhKeyExchangeTest` | no | no | Not hardened: RC4 reads a table at places that depend on the key. |
| Torrent files, v1, v2 and hybrid | `TorrentInfoTest`, `TorrentInfoV2Test` | no | fuzzed, `MetainfoRulesTest`, `RelativePathTest` |  |
| Making torrents | `CreateTorrentTest` | no | no |  |
| Magnet links | `MagnetUriTest` | no | fuzzed |  |
| Resume data | `ResumeDataTest` | `FastResumeTest`, `ResumeAutosaveTest` | fuzzed, `ResumeRulesTest` | Data without the sizes and times of the files leads to a full check. |
| gzip | `CompressionTest` | no | fuzzed |  |
| IP filter | `IpFilterTest` | `IpFilterEnforcementTest` | no |  |

## Exchange with peers

| | Alone | Together | Hostile input | What is missing |
|---|---|---|---|---|
| Peer messages and the handshake | `PeerMessageTest`, `PeerConnectionTest` | `LoopbackDownloadTest` | fuzzed, `HostilePeerMessageTest`, `HostileRequestTest` |  |
| Download and upload | no | `TwoEngineExchangeTest`, `LoopbackDownloadTest`, `MaxUploadsTest` | `CorruptPeerTest`, `InboundFloodTest`, `Wave5RobustnessTest`, `Wave6RobustnessTest` |  |
| Choice of pieces, end game | `PiecePickerTest`, `PiecePickerOptionsTest`, `PickOrderTest` | no | fuzzed |  |
| Super seeding | no | `SuperSeedTest` | no |  |
| v2 torrents and their hashes | `HashPickerTest`, `V2HashesTest` | `V2ExchangeTest` | `HashRequestFuzzTest`, `MerkleLimitsTest` |  |
| Metadata from peers | `UtMetadataTest` | `MagnetMetadataTest`, `MagnetEndToEndTest` | fuzzed, `HostileExtensionTest` |  |
| Peer exchange | `UtPexTest` | `PexExchangeTest` | fuzzed, `HostileExtensionTest` |  |
| TCP and µTP | `UtpStreamTest` | `UtpEngineExchangeTest`, `TcpServerTest` | fuzzed, `UtpManagerTest` | Not tried with other clients over the Internet. |
| Encryption of the connection | `MseCryptoTest` | `MseHandshakeTest`, `TwoEngineExchangeTest` | fuzzed | It hides the protocol from a glance. It is no protection from anybody who tries. |
| Rate limits | `BandwidthTest` | `RateLimiterTest` | no |  |

## Finding peers

| | Alone | Together | Hostile input | What is missing |
|---|---|---|---|---|
| HTTP and UDP trackers | `UdpTrackerCodecTest` | `TrackerSocketTest`, `ScrapeTest` | fuzzed |  |
| DHT | `DhtMessageTest`, `RoutingTableTest`, `DhtNodeTest`, `DhtTraversalTest` | no | fuzzed, `HostileDhtMessageTest` | Tested in a small network of its own, and not in the public one. |
| Web seeds | `WebSeedTest` | `WebSeedDownloadTest` | fuzzed |  |
| Port mapping with UPnP and NAT-PMP | `NatPmpTest`, `UpnpDiscoveryTest`, `UpnpMappingTest` | `UpnpGatewayTest` | fuzzed | Tested with a made-up router, and with no real one. |
| Local service discovery | `LsdMessageTest` | `LocalDiscoveryTest` | no | Tested in a made-up network, and between no two devices. It does nothing on iOS. |

## Around it

| | Alone | Together | Hostile input | What is missing |
|---|---|---|---|---|
| Proxies: SOCKS4, SOCKS5 and HTTP | no | `Socks4Test`, `Socks5Test`, `Socks5UdpTest`, `HttpProxyTest`, `HttpTrackerProxyTest` | fuzzed, `ProxyHandshakeTest` |  |
| Anonymous mode and rules for addresses | `OutboundTest` | `PrivacyTest` | fuzzed, `SecretSourcesTest` |  |
| Files on disk | `FileDiskIoTest`, `FilesOnDiskTest`, `FileAccessTest` | `FilesOnDiskLiveTest` | `FileDiskIoRulesTest`, `StorageFailureTest`, `FullDiskTest` | Writes go straight to the file. There is no cache. |
| Files in a folder that the user picked, on Android | `DocumentDiskIoTest` | no | no | The descriptors are substitutes. An emulator writes with real ones, but not into a picked folder. |
| Queue and seeding limits | `SeedingLimitsTest` | `QueueManagementTest`, `SeedTimeLimitTest` | no |  |
| Events, alerts and states | `TorrentEventsTest`, `TorrentStateTest` | `AlertsTest`, `FailureReportsTest` | `AlertLimitTest` |  |
| Settings while it runs | `EngineSettingsTest` | `SwitchesTest`, `NetworkSettingsTest` | no | Not every setting has an effect. The list says which. |

## Where the results are

Results are not written down here, because they would be old tomorrow. Each run of [ci.yml](https://github.com/yuroyami/KiteTorrent/actions/workflows/ci.yml) keeps its reports for 90 days, with a `manifest.json` that names the commit, the command, the machine and every test class. A release keeps those files for good.

To make the same on your machine:

```bash
python3 .github/scripts/evidence.py jvm -- ./kotlin test -p jvm
```
