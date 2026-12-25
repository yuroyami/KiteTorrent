# Where the code comes from

KiteTorrent is a Kotlin translation of [libtorrent](https://github.com/arvidn/libtorrent) (Rasterbar), so it is a derivative work under the same license. [LICENSE](LICENSE) has the terms, and [NOTICE](NOTICE) has what libtorrent took from others. Both are in the JVM and Android artifacts, below `META-INF/licenses/`. The klibs for the other targets cannot hold them, but each source file in the sources artifacts has its own notice.

## The version of libtorrent

libtorrent **2.0.12**, as in its release archive:

| | |
|---|---|
| File | `libtorrent-rasterbar-2.0.12.tar.gz`, 4,689,934 bytes |
| SHA-256 | `25b898d02e02e43ee9a8ea5480c20007f129091b5754d0283f94e4d51d11a19e` |

Whoever compares something with libtorrent uses this archive, so that somebody else can do it again. Put it into `libtorrent-ref/`, which git ignores, and check it with `python3 .github/scripts/licenses.py --upstream FILE`. Issues and commits from before December 2026 speak of a copy of which nobody recorded the revision. It was called 2.0.12 as well, but nothing proves that it was the same.

## Which file follows which

The first lines of a source file name the files of libtorrent that it follows, and the authors in them. Some are close translations, some only take over a rule or a limit, and the comments in a file say which. A file without that line was written for KiteTorrent. Whoever ports something adds the line.

<!-- licenses.py --write writes what follows -->

| Here | In libtorrent |
|---|---|
| `kitetorrent/src/…/Bitfield.kt` | `include/libtorrent/bitfield.hpp` |
| `kitetorrent/src/…/Fingerprint.kt` | `include/libtorrent/fingerprint.hpp`, `src/fingerprint.cpp` |
| `kitetorrent/src/…/Hex.kt` | `src/hex.cpp` |
| `kitetorrent/src/…/PeerId.kt` | `src/generate_peer_id.cpp`, `src/string_util.cpp` |
| `kitetorrent/src/…/Version.kt` | `include/libtorrent/version.hpp` |
| `kitetorrent/src/…/alert/Alert.kt` | `include/libtorrent/alert.hpp` |
| `kitetorrent/src/…/alert/AlertBases.kt` | `include/libtorrent/alert_types.hpp` |
| `kitetorrent/src/…/alert/AlertEnums.kt` | `include/libtorrent/info_hash.hpp`, `include/libtorrent/torrent_status.hpp`, `include/libtorrent/tracker_manager.hpp` |
| `kitetorrent/src/…/alert/PeerAlerts.kt` | `include/libtorrent/alert_types.hpp`, `src/alert.cpp` |
| `kitetorrent/src/…/alert/SessionAlerts.kt` | `include/libtorrent/alert_types.hpp`, `src/alert.cpp` |
| `kitetorrent/src/…/alert/TorrentLifecycleAlerts.kt` | `include/libtorrent/alert_types.hpp`, `src/alert.cpp` |
| `kitetorrent/src/…/alert/TorrentStatusAlerts.kt` | `include/libtorrent/alert_types.hpp`, `src/alert.cpp` |
| `kitetorrent/src/…/alert/TrackerAlerts.kt` | `include/libtorrent/alert_types.hpp`, `src/alert.cpp` |
| `kitetorrent/src/…/bandwidth/BandwidthChannel.kt` | `include/libtorrent/aux_/bandwidth_limit.hpp`, `src/bandwidth_limit.cpp` |
| `kitetorrent/src/…/bandwidth/BandwidthManager.kt` | `include/libtorrent/aux_/bandwidth_manager.hpp`, `src/bandwidth_manager.cpp` |
| `kitetorrent/src/…/bandwidth/BandwidthSocket.kt` | `include/libtorrent/aux_/bandwidth_socket.hpp` |
| `kitetorrent/src/…/bandwidth/BwRequest.kt` | `include/libtorrent/aux_/bandwidth_queue_entry.hpp`, `src/bandwidth_queue_entry.cpp` |
| `kitetorrent/src/…/bencode/Bdecode.kt` | `src/bdecode.cpp` |
| `kitetorrent/src/…/bencode/BdecodeNode.kt` | `include/libtorrent/bdecode.hpp` |
| `kitetorrent/src/…/bencode/Bencode.kt` | `include/libtorrent/bencode.hpp` |
| `kitetorrent/src/…/bencode/BencodeError.kt` | `include/libtorrent/bdecode.hpp` |
| `kitetorrent/src/…/bencode/Entry.kt` | `include/libtorrent/entry.hpp` |
| `kitetorrent/src/…/compression/Gzip.kt` | `src/gzip.cpp` |
| `kitetorrent/src/…/compression/Inflate.kt` | `include/libtorrent/puff.hpp`, `src/puff.cpp` |
| `kitetorrent/src/…/compression/InflateException.kt` | `include/libtorrent/gzip.hpp`, `include/libtorrent/puff.hpp`, `src/gzip.cpp`, `src/puff.cpp` |
| `kitetorrent/src/…/crypto/DiffieHellman.kt` | `src/pe_crypto.cpp` |
| `kitetorrent/src/…/crypto/Hasher.kt` | `include/libtorrent/hasher.hpp` |
| `kitetorrent/src/…/crypto/MseCrypto.kt` | `include/libtorrent/settings_pack.hpp`, `src/bt_peer_connection.cpp`, `src/pe_crypto.cpp` |
| `kitetorrent/src/…/crypto/Rc4.kt` | `src/pe_crypto.cpp` |
| `kitetorrent/src/…/crypto/Sha1.kt` | `src/sha1.cpp` |
| `kitetorrent/src/…/crypto/Sha256.kt` | `src/sha256.cpp` |
| `kitetorrent/src/…/dht/CompactNodeInfo.kt` | `src/kademlia/node.cpp` |
| `kitetorrent/src/…/dht/DhtItem.kt` | `include/libtorrent/kademlia/item.hpp`, `include/libtorrent/kademlia/types.hpp`, `src/kademlia/item.cpp` |
| `kitetorrent/src/…/dht/DhtMessage.kt` | `src/kademlia/find_data.cpp`, `src/kademlia/get_item.cpp`, `src/kademlia/get_peers.cpp`, `src/kademlia/msg.cpp`, `src/kademlia/node.cpp`, `src/kademlia/put_data.cpp` |
| `kitetorrent/src/…/dht/DhtStorage.kt` | `src/kademlia/dht_storage.cpp` |
| `kitetorrent/src/…/dht/KeyDesc.kt` | `include/libtorrent/kademlia/msg.hpp`, `src/kademlia/msg.cpp` |
| `kitetorrent/src/…/dht/NodeEntry.kt` | `include/libtorrent/kademlia/node_entry.hpp`, `src/kademlia/node_entry.cpp` |
| `kitetorrent/src/…/dht/NodeId.kt` | `include/libtorrent/kademlia/node_id.hpp`, `src/kademlia/node.cpp`, `src/kademlia/node_id.cpp` |
| `kitetorrent/src/…/dht/RoutingTable.kt` | `include/libtorrent/kademlia/routing_table.hpp`, `src/kademlia/routing_table.cpp`, `src/settings_pack.cpp` |
| `kitetorrent/src/…/error/HttpError.kt` | `include/libtorrent/error_code.hpp`, `src/error_code.cpp` |
| `kitetorrent/src/…/error/LibtorrentError.kt` | `include/libtorrent/error_code.hpp`, `src/error_code.cpp` |
| `kitetorrent/src/…/extensions/ExtensionHandshake.kt` | `src/bt_peer_connection.cpp` |
| `kitetorrent/src/…/extensions/UtMetadata.kt` | `src/ut_metadata.cpp` |
| `kitetorrent/src/…/extensions/UtPex.kt` | `src/ut_pex.cpp` |
| `kitetorrent/src/…/peer/Crc32c.kt` | `src/crc32c.cpp` |
| `kitetorrent/src/…/peer/Endpoint.kt` | `include/libtorrent/socket_io.hpp` |
| `kitetorrent/src/…/peer/IdentifyClient.kt` | `include/libtorrent/identify_client.hpp`, `src/identify_client.cpp` |
| `kitetorrent/src/…/peer/IpFilter.kt` | `include/libtorrent/ip_filter.hpp`, `src/ip_filter.cpp` |
| `kitetorrent/src/…/peer/PeerAddress.kt` | `src/ip_helpers.cpp` |
| `kitetorrent/src/…/peer/PeerList.kt` | `include/libtorrent/peer_list.hpp`, `src/peer_list.cpp` |
| `kitetorrent/src/…/peer/PeerPriority.kt` | `include/libtorrent/ip_voter.hpp`, `src/torrent_peer.cpp` |
| `kitetorrent/src/…/peer/PeerSource.kt` | `include/libtorrent/peer_info.hpp`, `include/libtorrent/pex_flags.hpp`, `src/request_blocks.cpp` |
| `kitetorrent/src/…/peer/PortFilter.kt` | `include/libtorrent/ip_filter.hpp`, `src/ip_filter.cpp` |
| `kitetorrent/src/…/peer/RangeFilter.kt` | `include/libtorrent/ip_filter.hpp`, `src/ip_filter.cpp` |
| `kitetorrent/src/…/peer/TorrentPeer.kt` | `include/libtorrent/torrent_peer.hpp`, `src/torrent_peer.cpp` |
| `kitetorrent/src/…/picker/DownloadPriority.kt` | `include/libtorrent/download_priority.hpp` |
| `kitetorrent/src/…/picker/PieceBlock.kt` | `include/libtorrent/piece_block.hpp` |
| `kitetorrent/src/…/picker/PiecePicker.kt` | `include/libtorrent/piece_picker.hpp`, `src/piece_picker.cpp` |
| `kitetorrent/src/…/picker/PieceState.kt` | `include/libtorrent/piece_picker.hpp` |
| `kitetorrent/src/…/protocol/Handshake.kt` | `src/bt_peer_connection.cpp` |
| `kitetorrent/src/…/protocol/HashRequestRules.kt` | `src/hash_picker.cpp` |
| `kitetorrent/src/…/protocol/PeerMessage.kt` | `include/libtorrent/bt_peer_connection.hpp`, `include/libtorrent/io.hpp`, `src/bt_peer_connection.cpp` |
| `kitetorrent/src/…/settings/BoolSettings.kt` | `include/libtorrent/settings_pack.hpp`, `src/settings_pack.cpp` |
| `kitetorrent/src/…/settings/IntSettings.kt` | `include/libtorrent/settings_pack.hpp`, `src/settings_pack.cpp` |
| `kitetorrent/src/…/settings/SettingTypes.kt` | `include/libtorrent/settings_pack.hpp` |
| `kitetorrent/src/…/settings/SettingsPack.kt` | `include/libtorrent/settings_pack.hpp`, `src/settings_pack.cpp` |
| `kitetorrent/src/…/settings/StringSettings.kt` | `include/libtorrent/settings_pack.hpp`, `src/settings_pack.cpp` |
| `kitetorrent/src/…/stat/Stat.kt` | `include/libtorrent/stat.hpp` |
| `kitetorrent/src/…/stat/StatChannel.kt` | `include/libtorrent/stat.hpp`, `src/stat.cpp` |
| `kitetorrent/src/…/torrent/CreateTorrent.kt` | `include/libtorrent/create_torrent.hpp`, `src/create_torrent.cpp` |
| `kitetorrent/src/…/torrent/FileStorage.kt` | `include/libtorrent/file_storage.hpp` |
| `kitetorrent/src/…/torrent/HashPicker.kt` | `src/hash_picker.cpp` |
| `kitetorrent/src/…/torrent/LoadTorrent.kt` | `src/load_torrent.cpp` |
| `kitetorrent/src/…/torrent/MagnetUri.kt` | `src/magnet_uri.cpp`, `src/parse_url.cpp` |
| `kitetorrent/src/…/torrent/Merkle.kt` | `include/libtorrent/aux_/merkle.hpp`, `src/merkle.cpp` |
| `kitetorrent/src/…/torrent/MerkleTree.kt` | `include/libtorrent/aux_/merkle_tree.hpp`, `src/merkle_tree.cpp` |
| `kitetorrent/src/…/torrent/TorrentInfo.kt` | `src/torrent_info.cpp` |
| `kitetorrent/src/…/torrent/TorrentRuntimeOptions.kt` | `include/libtorrent/add_torrent_params.hpp` |
| `kitetorrent/src/…/torrent/resume/ResumeData.kt` | `src/read_resume_data.cpp`, `src/write_resume_data.cpp` |
| `kitetorrent/src/…/torrent/resume/ResumeSnapshot.kt` | `include/libtorrent/add_torrent_params.hpp` |
| `kitetorrent/src/…/util/Base32.kt` | `src/escape_string.cpp` |
| `kitetorrent/src/…/util/BloomFilter.kt` | `include/libtorrent/bloom_filter.hpp`, `src/bloom_filter.cpp` |
| `kitetorrent/src/…/util/StringUtil.kt` | `include/libtorrent/string_util.hpp`, `src/escape_string.cpp`, `src/string_util.cpp` |
| `kitetorrent/src/…/util/UrlEscape.kt` | `src/escape_string.cpp` |
| `kitetorrent-session/src/…/session/dht/DhtNode.kt` | `src/kademlia/node.cpp` |
| `kitetorrent-session/src/…/session/dht/DhtRpc.kt` | `src/kademlia/rpc_manager.cpp` |
| `kitetorrent-session/src/…/session/dht/DhtTokens.kt` | `src/kademlia/node.cpp` |
| `kitetorrent-session/src/…/session/dht/DhtTraversal.kt` | `src/kademlia/traversal_algorithm.cpp` |
| `kitetorrent-session/src/…/session/disk/DiskIo.kt` | `include/libtorrent/disk_interface.hpp`, `include/libtorrent/storage_defs.hpp` |
| `kitetorrent-session/src/…/session/disk/FileDiskIo.kt` | `src/storage_utils.cpp` |
| `kitetorrent-session/src/…/session/disk/PartFile.kt` | `src/part_file.cpp` |
| `kitetorrent-session/src/…/session/engine/Choker.kt` | `src/choker.cpp` |
| `kitetorrent-session/src/…/session/engine/KiteTorrentEngine.kt` | `src/session_impl.cpp` |
| `kitetorrent-session/src/…/session/engine/TorrentSession.kt` | `src/request_blocks.cpp`, `src/torrent.cpp` |
| `kitetorrent-session/src/…/session/net/NatPmp.kt` | `src/natpmp.cpp` |
| `kitetorrent-session/src/…/session/net/Socks5.kt` | `src/udp_socket.cpp` |
| `kitetorrent-session/src/…/session/net/Upnp.kt` | `src/upnp.cpp` |
| `kitetorrent-session/src/…/session/net/UtpPacket.kt` | `include/libtorrent/aux_/utp_stream.hpp`, `src/utp_stream.cpp` |
| `kitetorrent-session/src/…/session/net/UtpSocketManager.kt` | `src/utp_socket_manager.cpp` |
| `kitetorrent-session/src/…/session/net/UtpStream.kt` | `src/utp_stream.cpp` |
| `kitetorrent-session/src/…/session/peer/Mse.kt` | `src/bt_peer_connection.cpp` |
| `kitetorrent-session/src/…/session/peer/PeerConnection.kt` | `src/bt_peer_connection.cpp`, `src/peer_connection.cpp` |
| `kitetorrent-session/src/…/session/peer/PeerState.kt` | `include/libtorrent/peer_connection.hpp` |
| `kitetorrent-session/src/…/session/peer/WebSeed.kt` | `src/file_storage.cpp`, `src/web_connection_base.cpp`, `src/web_peer_connection.cpp` |
| `kitetorrent-session/src/…/session/tracker/HttpTracker.kt` | `src/http_tracker_connection.cpp` |
| `kitetorrent-session/src/…/session/tracker/HttpTrackerCodec.kt` | `src/http_tracker_connection.cpp` |
| `kitetorrent-session/src/…/session/tracker/TrackerTypes.kt` | `include/libtorrent/announce_entry.hpp`, `include/libtorrent/tracker_manager.hpp`, `src/announce_entry.cpp` |
| `kitetorrent-session/src/…/session/tracker/UdpTracker.kt` | `src/udp_tracker_connection.cpp` |
| `kitetorrent-session/src/…/session/tracker/UdpTrackerCodec.kt` | `src/udp_tracker_connection.cpp` |
