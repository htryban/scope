#!/usr/bin/env python3
"""Fetch only the parts of Google's NDK that a cross build needs.

The NDK's own compilers are x86-64 only, but its headers and Bionic stub
libraries are not tied to a host. This reads the official zip with HTTP range
requests and extracts just the sysroot (one API level) and compiler-rt builtins.
Usage: fetch-sysroot.py <out dir>
"""
import concurrent.futures as cf, io, os, struct, sys, urllib.request, zipfile

NDK = "android-ndk-r29"
URL = f"https://dl.google.com/android/repository/{NDK}-linux.zip"
API = 29
ABIS = ["aarch64-linux-android"]
PRE = f"{NDK}/toolchains/llvm/prebuilt/linux-x86_64/"


def get(start, end):
    r = urllib.request.Request(URL, headers={"Range": f"bytes={start}-{end - 1}"})
    with urllib.request.urlopen(r, timeout=30) as f:
        assert f.status == 206, f.status
        return f.read()


class Remote(io.RawIOBase):
    def __init__(self):
        r = urllib.request.Request(URL, method="HEAD")
        with urllib.request.urlopen(r, timeout=30) as f:
            self.size = int(f.headers["Content-Length"])
        self.pos, self.tail_at = 0, max(0, self.size - (4 << 20))
        self.tail = get(self.tail_at, self.size)

    def seekable(self): return True
    def readable(self): return True
    def tell(self): return self.pos

    def seek(self, o, w=0):
        self.pos = o if w == 0 else (self.pos + o if w == 1 else self.size + o)
        return self.pos

    def read(self, n=-1):
        end = self.size if n < 0 else min(self.size, self.pos + n)
        a, self.pos = self.pos, end
        return self.tail[a - self.tail_at:end - self.tail_at] if a >= self.tail_at else get(a, end)


def wanted(n):
    if not n.startswith(PRE) or n.endswith("/"): return False
    p = n[len(PRE):]
    if p.startswith("sysroot/usr/include/"):
        q = p[len("sysroot/usr/include/"):]
        top = q.split("/")[0]
        return top != "c++" and not (top.endswith(("-android", "-androideabi")) and top not in ABIS)
    if any(p.startswith(f"sysroot/usr/lib/{a}/{API}/") for a in ABIS): return True
    return p.startswith("lib/clang/") and "libclang_rt.builtins-aarch64-android" in p


def main(out):
    z = zipfile.ZipFile(Remote())
    items = sorted((i for i in z.infolist() if wanted(i.filename)), key=lambda i: i.header_offset)
    # Neighbouring files are fetched together.
    runs, cur = [], []
    for i in items:
        if cur and (i.header_offset - (cur[-1].header_offset + cur[-1].compress_size) > 1 << 20
                    or i.header_offset - cur[0].header_offset > 8 << 20):
            runs.append(cur); cur = []
        cur.append(i)
    runs.append(cur)
    print(len(items), "files in", len(runs), "ranges")

    def run(r):
        base, end = r[0].header_offset, r[-1].header_offset + r[-1].compress_size + 4096
        data = get(base, min(end, z.fp.size))
        import zlib
        for i in r:
            o = i.header_offset - base
            nl, el = struct.unpack("<HH", data[o + 26:o + 30])
            s = o + 30 + nl + el
            raw = data[s:s + i.compress_size]
            if i.compress_type == 8: raw = zlib.decompress(raw, -15)
            assert zlib.crc32(raw) == i.CRC, i.filename
            path = os.path.join(out, i.filename[len(PRE):])
            os.makedirs(os.path.dirname(path), exist_ok=True)
            if (i.external_attr >> 16) & 0o170000 == 0o120000:
                if os.path.lexists(path): os.remove(path)
                os.symlink(raw.decode(), path)
            else:
                with open(path, "wb") as f: f.write(raw)

    with cf.ThreadPoolExecutor(6) as ex: list(ex.map(run, runs))


main(sys.argv[1])
