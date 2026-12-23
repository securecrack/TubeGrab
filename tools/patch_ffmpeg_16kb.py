#!/usr/bin/env python3
"""Make the prebuilt youtubedl-android FFmpeg payload 16 KB page-size compatible.

youtubedl-android 0.18.1 ships an FFmpeg package whose 64-bit bundled shared
libraries (libwebp, libwebpmux, libwebpdemux, libwebpdecoder, libsharpyuv) are
linked with 4 KB (0x1000) segment alignment.  Android 15+ devices (and newer
emulator images) may use 16 KB memory pages, in which case the dynamic linker
refuses to load them:

    CANNOT LINK EXECUTABLE ".../libffmpeg.so":
    ".../libwebpmux.so" program alignment (4096) cannot be smaller than
    system page size (16384)

Only those five libraries are affected.  The FFmpeg payload itself is built
from Termux packages, so this script swaps the five 4 KB libraries for the
corresponding 16 KB-aligned builds of the same Termux `libwebp` package
(same exported symbol sets, same SONAMEs, same NEEDED libraries), then repacks
the AAR.  No other library is touched.

The patched AAR is published as a GitHub release asset of this repository and
consumed by `settings.gradle.kts` (see the `TubeGrabDeps` ivy repository).

Usage:
    python3 tools/patch_ffmpeg_16kb.py patch-aar  in.aar out.aar [--cache DIR]
    python3 tools/patch_ffmpeg_16kb.py verify-aar ffmpeg-0.18.1-16kb.aar
"""
import hashlib
import io
import lzma
import os
import struct
import sys
import tarfile
import tempfile
import urllib.request
import zipfile

PAGE_16K = 0x4000
PT_LOAD = 1
PT_DYNAMIC = 2
PT_GNU_RELRO = 0x6474E552
PT_GNU_STACK = 0x6474E551

WEBP_LIBS = (
    "libwebp.so",
    "libwebpmux.so",
    "libwebpdemux.so",
    "libwebpdecoder.so",
    "libsharpyuv.so",
)

# Termux `libwebp` 1.6.0.0.0.1+really1.6.0, built with 16 KB ELF alignment.
TERMUX_BASE = "https://packages.termux.dev/apt/termux-main/"
TERMUX_DEBS = {
    "aarch64": {
        "path": "pool/main/libw/libwebp/libwebp_1.6.0.0.0.1+really1.6.0_aarch64.deb",
        "sha256": "8ba7fcfadd1a9957a7632c6407d6ef3e41d34dbd96a41769b245592ed4559045",
    },
    "x86_64": {
        "path": "pool/main/libw/libwebp/libwebp_1.6.0.0.0.1+really1.6.0_x86_64.deb",
        "sha256": "3274f3b6b3b765ed5cfb3d33cf309a2222de7766ad53f0eaefcbe89563f2f7a3",
    },
}

# ABI directory inside the AAR -> Termux architecture.
ABI_TO_TERMUX = {
    "arm64-v8a": "aarch64",
    "x86_64": "x86_64",
}


def parse_phdrs(data: bytes):
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        return None
    e_phoff = struct.unpack_from("<Q", data, 0x20)[0]
    e_phentsize = struct.unpack_from("<H", data, 0x36)[0]
    e_phnum = struct.unpack_from("<H", data, 0x38)[0]
    phdrs = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, off
        )
        phdrs.append(
            {
                "type": p_type,
                "flags": p_flags,
                "offset": p_offset,
                "vaddr": p_vaddr,
                "filesz": p_filesz,
                "memsz": p_memsz,
                "align": p_align,
            }
        )
    return phdrs


def compliance_problems(data: bytes):
    """Return a list of 16 KB-page-size problems for an ELF64 (empty == OK)."""
    phdrs = parse_phdrs(data)
    if phdrs is None:
        return ["not-elf64"]
    problems = []
    loads = [p for p in phdrs if p["type"] == PT_LOAD]
    if not loads:
        problems.append("no-pt-load")
    for p in loads:
        if p["align"] < PAGE_16K:
            problems.append(f"load-align-{p['align']:#x}")
        if (p["offset"] % PAGE_16K) != (p["vaddr"] % PAGE_16K):
            problems.append("load-offset-vaddr-mismatch")
    prev_end = None
    for p in loads:
        page_start = p["vaddr"] & ~(PAGE_16K - 1)
        if prev_end is not None and prev_end > page_start:
            problems.append("page-overlap")
        prev_end = p["vaddr"] + p["memsz"]
    # Android 17's FixMinAlignFor16KiB() checks the RELRO end alignment when
    # RELRO is a prefix of the first RW LOAD segment.
    relros = [p for p in phdrs if p["type"] == PT_GNU_RELRO]
    if len(relros) > 1:
        problems.append("multiple-relro")
    elif relros:
        relro = relros[0]
        for p in loads:
            if p["vaddr"] == relro["vaddr"] and p["memsz"] > relro["memsz"]:
                relro_end = relro["vaddr"] + relro["memsz"]
                if relro_end % PAGE_16K != 0:
                    problems.append(f"relro-end-{relro_end:#x}-not-16k-aligned")
    return problems


def dyn_info(data: bytes):
    """Return NEEDED/SONAME lists for an ELF64 shared library."""
    phdrs = parse_phdrs(data)
    loads = [p for p in phdrs if p["type"] == PT_LOAD]
    dyn = next(p for p in phdrs if p["type"] == PT_DYNAMIC)

    def v2o(v):
        for p in loads:
            if p["vaddr"] <= v < p["vaddr"] + p["filesz"]:
                return p["offset"] + (v - p["vaddr"])
        raise ValueError(f"unmapped vaddr {v:#x}")

    ents = []
    for o in range(dyn["offset"], dyn["offset"] + dyn["filesz"], 16):
        tag, val = struct.unpack_from("<qQ", data, o)
        if tag == 0:
            break
        ents.append((tag, val))
    strtab = v2o(next(v for t, v in ents if t == 5))

    def getstr(idx):
        end = data.index(b"\0", strtab + idx)
        return data[strtab + idx : end].decode("utf-8", "replace")

    return {
        "needed": [getstr(v) for t, v in ents if t == 1],
        "soname": [getstr(v) for t, v in ents if t == 14],
    }


def exported_symbols(data: bytes):
    """Return the set of defined global/weak dynamic symbol names."""
    e_shoff = struct.unpack_from("<Q", data, 0x28)[0]
    e_shentsize = struct.unpack_from("<H", data, 0x3A)[0]
    e_shnum = struct.unpack_from("<H", data, 0x3C)[0]
    symtab = strtab = None
    syment = 24
    n = 0
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        (
            sh_name,
            sh_type,
            sh_flags,
            sh_addr,
            sh_offset,
            sh_size,
            sh_link,
            sh_info,
            sh_addralign,
            sh_entsize,
        ) = struct.unpack_from("<IIQQQQIIQQ", data, off)
        if sh_type == 11:  # SHT_DYNSYM
            symtab = sh_offset
            syment = sh_entsize or 24
            n = sh_size // syment
            link_off = e_shoff + sh_link * e_shentsize
            strtab = struct.unpack_from("<Q", data, link_off + 24)[0]
    defined = set()
    if symtab is None:
        return defined

    def getstr(idx):
        end = data.index(b"\0", strtab + idx)
        return data[strtab + idx : end].decode("utf-8", "replace")

    for i in range(1, n):
        st_name, st_info, st_other, st_shndx, st_value, st_size = struct.unpack_from(
            "<IBBHQQ", data, symtab + i * syment
        )
        if st_name == 0 or st_shndx == 0:
            continue
        if (st_info >> 4) in (1, 2):  # STB_GLOBAL / STB_WEAK
            defined.add(getstr(st_name))
    return defined


def fetch_termux_debs(cache_dir: str):
    """Return {arch: {lib_name: bytes}} for the pinned Termux libwebp builds."""
    os.makedirs(cache_dir, exist_ok=True)
    result = {}
    for arch, meta in TERMUX_DEBS.items():
        deb_path = os.path.join(cache_dir, f"libwebp-{arch}.deb")
        if not os.path.exists(deb_path):
            url = TERMUX_BASE + meta["path"]
            print(f"downloading {url}")
            data = urllib.request.urlopen(url, timeout=180).read()
            with open(deb_path, "wb") as f:
                f.write(data)
        with open(deb_path, "rb") as f:
            deb = f.read()
        digest = hashlib.sha256(deb).hexdigest()
        if digest != meta["sha256"]:
            raise SystemExit(
                f"unexpected sha256 for {deb_path}: {digest} != {meta['sha256']}"
            )
        if deb[:8] != b"!<arch>\n":
            raise SystemExit(f"{deb_path} is not an ar archive")
        pos = 8
        libs = {}
        while pos + 60 <= len(deb):
            hdr = deb[pos : pos + 60]
            name = hdr[:16].decode().strip().rstrip("/")
            size = int(hdr[48:58].decode().strip())
            payload = deb[pos + 60 : pos + 60 + size]
            pos += 60 + size + (size & 1)
            if not name.startswith("data.tar"):
                continue
            if name.endswith(".xz"):
                raw = lzma.decompress(payload)
            elif name.endswith(".gz"):
                import gzip

                raw = gzip.decompress(payload)
            else:
                raise SystemExit(f"unsupported deb data member {name}")
            with tarfile.open(fileobj=io.BytesIO(raw)) as tf:
                for m in tf.getmembers():
                    base = os.path.basename(m.name)
                    if m.isfile() and base in WEBP_LIBS:
                        libs[base] = tf.extractfile(m).read()
            break
        missing = [name for name in WEBP_LIBS if name not in libs]
        if missing:
            raise SystemExit(f"missing libraries in Termux libwebp ({arch}): {missing}")
        result[arch] = libs
    return result


def replace_inner_zip(payload: bytes, replacements):
    """Repack a libffmpeg.zip.so payload replacing selected usr/lib/*.so files."""
    src = zipfile.ZipFile(io.BytesIO(payload))
    out = io.BytesIO()
    replaced = set()
    with zipfile.ZipFile(out, "w") as dst:
        for info in src.infolist():
            base = os.path.basename(info.filename)
            data = src.read(info.filename)
            if "/lib/" in info.filename and base in replacements:
                new = replacements[base]
                problems = compliance_problems(new)
                if problems:
                    raise SystemExit(f"Termux {base} is not 16 KB compliant: {problems}")
                if data[:4] == b"\x7fELF":
                    old_info = dyn_info(data)
                    new_info = dyn_info(new)
                    if old_info["soname"] != new_info["soname"]:
                        raise SystemExit(f"SONAME mismatch for {base}")
                    missing = exported_symbols(data) - exported_symbols(new)
                    if missing:
                        raise SystemExit(f"missing exported symbols in {base}: {sorted(missing)}")
                data = new
                replaced.add(base)
            zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            zi.internal_attr = info.internal_attr
            zi.create_system = info.create_system
            dst.writestr(zi, data)
    if replaced != set(replacements):
        raise SystemExit(
            f"payload did not contain all expected libraries: missing {sorted(set(replacements) - replaced)}"
        )
    return out.getvalue()


def patch_aar(in_aar: str, out_aar: str, cache_dir: str):
    webp = fetch_termux_debs(cache_dir)
    tmp = out_aar + ".tmp"
    with zipfile.ZipFile(in_aar) as src, zipfile.ZipFile(tmp, "w") as dst:
        for info in src.infolist():
            data = src.read(info.filename)
            parts = info.filename.split("/")
            if (
                len(parts) == 3
                and parts[0] == "jni"
                and parts[1] in ABI_TO_TERMUX
                and parts[2] == "libffmpeg.zip.so"
            ):
                arch = ABI_TO_TERMUX[parts[1]]
                print(f"patching {info.filename} with Termux libwebp ({arch})")
                data = replace_inner_zip(data, webp[arch])
            zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            zi.internal_attr = info.internal_attr
            zi.create_system = info.create_system
            dst.writestr(zi, data)
    os.replace(tmp, out_aar)


def verify_aar(aar_path: str):
    problems = []
    with zipfile.ZipFile(aar_path) as z:
        for info in z.infolist():
            name = info.filename
            if not name.endswith(".so") and not name.endswith(".zip.so"):
                continue
            data = z.read(name)
            if name.endswith(".zip.so"):
                with zipfile.ZipFile(io.BytesIO(data)) as inner:
                    for entry in inner.infolist():
                        if not entry.filename.endswith(".so"):
                            continue
                        lib = inner.read(entry.filename)
                        if lib[:4] != b"\x7fELF" or lib[4] != 2:
                            continue  # 32-bit ABIs / symlink placeholders
                        probs = compliance_problems(lib)
                        if probs:
                            problems.append(f"{name}!{entry.filename}: {probs}")
            else:
                if data[:4] != b"\x7fELF" or data[4] != 2:
                    continue
                probs = compliance_problems(data)
                if probs:
                    problems.append(f"{name}: {probs}")
    if problems:
        for p in problems:
            print("NOT 16 KB COMPLIANT:", p)
        raise SystemExit(1)
    print(f"{aar_path}: all 64-bit ELF libraries are 16 KB page-size compliant")


def main(argv):
    if len(argv) >= 4 and argv[1] == "patch-aar":
        cache = os.environ.get("TUBEGRAB_WEBP_CACHE") or os.path.join(
            tempfile.gettempdir(), "tubegrab-termux-webp"
        )
        if "--cache" in argv:
            cache = argv[argv.index("--cache") + 1]
        patch_aar(argv[2], argv[3], cache)
        verify_aar(argv[3])
    elif len(argv) == 3 and argv[1] == "verify-aar":
        verify_aar(argv[2])
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv)
