import hashlib
import struct
import sys
import tarfile

BUILD_LOGS = ("var/log/apt/", "var/log/dpkg.log", "var/log/alternatives.log", "var/cache/ldconfig/aux-cache")


def trust_store(body):
    def take(kind, offset):
        size = struct.calcsize(kind)
        return struct.unpack(kind, body[offset:offset + size])[0], offset + size

    def block(kind, offset):
        size, offset = take(kind, offset)
        if offset + size > len(body):
            raise ValueError("truncated trust store")
        return body[offset:offset + size], offset + size

    magic, version, count = struct.unpack(">III", body[:12])
    if (magic, version) != (0xFEEDFEED, 2):
        raise ValueError("unknown trust store format")
    offset, entries = 12, []
    for _ in range(count):
        tag, offset = take(">I", offset)
        if tag != 2:
            raise ValueError("unexpected trust store entry")
        alias, offset = block(">H", offset)
        offset += 8
        kind, offset = block(">H", offset)
        certificate, offset = block(">I", offset)
        entries.append((alias, kind, certificate))
    if offset + 20 != len(body):
        raise ValueError("unexpected trust store length")
    return repr(sorted(entries)).encode()


def normalized(path, body):
    if path.startswith(BUILD_LOGS):
        return b""
    if path in ("etc/shadow", "etc/shadow-"):
        return b"\n".join(b":".join(field for index, field in enumerate(line.split(b":")) if index != 2)
                          for line in body.split(b"\n"))
    if path.endswith("lib/security/cacerts"):
        return trust_store(body)
    return body


def listing(stream):
    lines = []
    with tarfile.open(fileobj=stream, mode="r|") as archive:
        for item in archive:
            path = item.name.removeprefix("./").strip("/")
            digest = "-"
            if item.isfile():
                digest = hashlib.sha256(normalized(path, archive.extractfile(item).read())).hexdigest()
            lines.append(f"{path}\t{item.type.decode()}\t{item.mode:o}\t{item.uid}:{item.gid}\t{item.linkname}\t{digest}")
    return sorted(lines)


if __name__ == "__main__":
    print("\n".join(listing(sys.stdin.buffer)))
