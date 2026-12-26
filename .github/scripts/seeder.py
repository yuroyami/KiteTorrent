"""A BitTorrent peer for trying apps. It shares no code with the library.

It has one torrent, sends its metadata and its blocks, and counts them. TCP only, without encryption.
"""
import hashlib
import socket
import struct
import threading
import time

BLOCK = 16 * 1024


def bencode(value):
    if isinstance(value, int):
        return b"i%de" % value
    if isinstance(value, str):
        value = value.encode()
    if isinstance(value, bytes):
        return b"%d:%s" % (len(value), value)
    return b"d" + b"".join(bencode(k) + bencode(value[k]) for k in sorted(value)) + b"e"


def address():
    """One of this machine in its network. The engine takes no address of its own machine from a link."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as one:
        one.connect(("192.0.2.1", 9))  # sends nothing
        return one.getsockname()[0]


def number(name, message):
    """The number that follows [name] in a dictionary. Enough for the two messages that we read."""
    start = message.index(bencode(name) + b"i") + len(bencode(name)) + 1
    return int(message[start:message.index(b"e", start)])


class Seeder:
    def __init__(self, data, name="t.bin", piece=32 * 1024, rate=200_000):
        self.data, self.piece, self.rate = data, piece, rate
        self.sent = []  # (piece, offset) of each block, in order
        self.most = None  # after this many blocks it sends only one in a second
        hashes = b"".join(hashlib.sha1(data[i:i + piece]).digest() for i in range(0, len(data), piece))
        self.pieces = len(hashes) // 20
        self.info = bencode({"length": len(data), "name": name, "piece length": piece, "pieces": hashes})
        self.hash = hashlib.sha1(self.info).digest()
        self.server = socket.create_server(("", 0))
        threading.Thread(target=self._accept, daemon=True).start()
        self.link = f"magnet:?xt=urn:btih:{self.hash.hex()}&x.pe={address()}:{self.server.getsockname()[1]}"

    def _accept(self):
        while True:
            peer, _ = self.server.accept()
            threading.Thread(target=self._serve, args=(peer,), daemon=True).start()

    def _serve(self, peer):
        def read(count):
            got = b""
            while len(got) < count:
                more = peer.recv(count - len(got))
                if not more:
                    raise EOFError
                got += more
            return got

        def say(kind, body=b""):
            peer.sendall(struct.pack(">IB", len(body) + 1, kind) + body)

        with peer:
            try:
                hello = read(68)
                # An encrypted beginning looks like noise. The other side tries again without.
                if hello[:20] != b"\x13BitTorrent protocol" or hello[28:48] != self.hash:
                    return
                peer.sendall(hello[:20] + b"\0\0\0\0\0\x10\0\0" + self.hash + b"-TS0001-" + b"x" * 12)
                say(20, b"\0" + bencode({"m": {"ut_metadata": 3}, "metadata_size": len(self.info)}))
                say(5, bytes((sum(0x80 >> (i % 8) for i in range(b * 8, min(b * 8 + 8, self.pieces)))) for b in range((self.pieces + 7) // 8)))
                theirs = None
                while True:
                    size, = struct.unpack(">I", read(4))
                    if not size:
                        continue
                    message = read(size)
                    kind, body = message[0], message[1:]
                    if kind == 2:
                        say(1)
                    elif kind == 20 and body[0] == 0:
                        theirs = number("ut_metadata", body) if bencode("ut_metadata") in body else None
                    elif kind == 20 and body[0] == 3 and number("msg_type", body) == 0:
                        part = number("piece", body)
                        what = {"msg_type": 1, "piece": part, "total_size": len(self.info)}
                        say(20, bytes([theirs]) + bencode(what) + self.info[part * BLOCK:(part + 1) * BLOCK])
                    elif kind == 6:
                        index, offset, length = struct.unpack(">III", body)
                        at = index * self.piece + offset
                        time.sleep(length / self.rate if self.most is None or len(self.sent) < self.most else 1)
                        say(7, struct.pack(">II", index, offset) + self.data[at:at + length])
                        self.sent.append((index, offset))
            except (EOFError, OSError):
                pass
