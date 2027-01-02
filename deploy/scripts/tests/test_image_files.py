import io
import struct
import sys
import tarfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import image_files as target

CACERTS = "opt/java/openjdk/lib/security/cacerts"


def store(date, certificate=b"cert", seal=b"s" * 20):
    return (struct.pack(">III", 0xFEEDFEED, 2, 1) + struct.pack(">I", 2) + struct.pack(">H", 4) + b"root"
            + struct.pack(">Q", date) + struct.pack(">H", 5) + b"X.509"
            + struct.pack(">I", len(certificate)) + certificate + seal)


def image(files, *, modes=None, owner=0, when=1, links=None):
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w") as archive:
        for name, body in files.items():
            item = tarfile.TarInfo(name)
            item.size, item.mtime, item.uid = len(body), when, owner
            item.mode = (modes or {}).get(name, 0o644)
            archive.addfile(item, io.BytesIO(body))
        for name, to in (links or {}).items():
            item = tarfile.TarInfo(name)
            item.type, item.linkname = tarfile.SYMTYPE, to
            archive.addfile(item)
    data.seek(0)
    return target.listing(data)


class ImageFilesTest(unittest.TestCase):
    base = {"app/app.jar": b"jar", "usr/bin/tool": b"tool", "etc/shadow": b"root:*:20819:0:99999:7:::\n",
            "var/log/apt/history.log": b"one", CACERTS: store(1)}

    def test_only_build_time_marks_may_differ(self):
        later = {**self.base, "etc/shadow": b"root:*:20820:0:99999:7:::\n", "var/log/apt/history.log": b"two",
                 CACERTS: store(2, seal=b"t" * 20)}
        self.assertEqual(image(self.base), image(later, when=2))
        self.assertEqual(image(self.base), image(dict(reversed(self.base.items()))))

    def test_every_other_difference_is_visible(self):
        reference = image(self.base)
        for name, changed in (
            ("content", image({**self.base, "usr/bin/tool": b"changed"})),
            ("extra", image({**self.base, "usr/bin/extra": b""})),
            ("missing", image({key: body for key, body in self.base.items() if key != "usr/bin/tool"})),
            ("mode", image(self.base, modes={"usr/bin/tool": 0o4755})),
            ("owner", image(self.base, owner=1)),
            ("link", image(self.base, links={"usr/bin/other": "tool"})),
            ("password", image({**self.base, "etc/shadow": b"root::20819:0:99999:7:::\n"})),
            ("trusted root", image({**self.base, CACERTS: store(1, b"evil")})),
        ):
            with self.subTest(name=name):
                self.assertNotEqual(reference, changed)

    def test_unreadable_trust_store_is_refused(self):
        for body in (b"", b"x" * 40, store(1)[:-1], store(1) + b"x"):
            with self.subTest(body=body[:4]), self.assertRaises((ValueError, struct.error)):
                image({CACERTS: body})


if __name__ == "__main__":
    unittest.main()
