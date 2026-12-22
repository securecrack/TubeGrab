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

This script rewrites the affected ELF64 libraries inside the AAR's
`jni/<abi>/libffmpeg.zip.so` payloads using `patchelf --page-size 16384`
(which re-lays out the LOAD segments, RELRO boundary and dynamic addresses
for 16 KB pages), then repacks the AAR.

The patched AAR is published as a GitHub release asset of this repository and
consumed by `settings.gradle.kts` (see the `TubeGrabDeps` ivy repository).

Usage:
    python3 tools/patch_ffmpeg_16kb.py patch-aar  in.aar out.aar
    python3 tools/patch_ffmpeg_16kb.py verify-aar ffmpeg-0.18.1-16kb.aar
    python3 tools/patch_ffmpeg_16kb.py patch-aar  in.aar out.aar --patchelf /usr/bin/patchelf
"""
import io
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

PAGE_16K = 0x4000
PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552
PT_DYNAMIC = 2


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


def needs_patch(data: bytes) -> bool:
    if parse_phdrs(data) is None:
        return False
    if data[4] != 2:
        return False
    return bool(compliance_problems(data))


def find_patchelf(explicit=None) -> str:
    if explicit:
        return explicit
    env = os.environ.get("PATCHELF")
    if env:
        return env
    exe = shutil.which("patchelf")
    if not exe:
        raise SystemExit("patchelf not found; install it or pass --patchelf / set PATCHELF")
    return exe


def patchelf_fix(data: bytes, patchelf: str) -> bytes:
    with tempfile.TemporaryDirectory() as td:
        path = os.path.join(td, "lib.so")
        with open(path, "wb") as f:
            f.write(data)
        soname = subprocess.run(
            [patchelf, "--print-soname", path], check=True, capture_output=True, text=True
        ).stdout.strip()
        old_rpath = subprocess.run(
            [patchelf, "--print-rpath", path], check=True, capture_output=True, text=True
        ).stdout.strip()
        cmd = [patchelf, "--page-size", str(PAGE_16K)]
        if soname:
            cmd += ["--set-soname", soname]
        else:
            # Force patchelf to rewrite the file without changing behaviour.
            cmd += ["--force-rpath", "--set-rpath", old_rpath or "$ORIGIN"]
        cmd += [path]
        subprocess.run(cmd, check=True)
        with open(path, "rb") as f:
            patched = f.read()
    problems = compliance_problems(patched)
    if problems:
        # Try patching again: patchelf is not always idempotent when the file
        # was already rewritten once and the RELRO boundary needs realigning.
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "lib.so")
            with open(path, "wb") as f:
                f.write(patched)
            cmd = [patchelf, "--page-size", str(PAGE_16K), "--set-soname", soname or "lib.so", path]
            subprocess.run(cmd, check=True)
            with open(path, "rb") as f:
                patched = f.read()
        problems = compliance_problems(patched)
    if problems:
        raise SystemExit(f"patchelf result still not 16 KB compliant: {problems}")
    return patched


def rebuild_zip(in_bytes: bytes, transform) -> bytes:
    """Repack a zip preserving entry metadata; transform(name, data) -> data|None."""
    zin = zipfile.ZipFile(io.BytesIO(in_bytes))
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zout:
        for info in zin.infolist():
            data = zin.read(info.filename)
            out_data = transform(info.filename, data)
            if out_data is None:
                out_data = data
            zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            zi.internal_attr = info.internal_attr
            zi.create_system = info.create_system
            zi.flag_bits = info.flag_bits
            zout.writestr(zi, out_data)
    return buf.getvalue()


def patch_payload(payload: bytes, patchelf: str, label: str) -> tuple[bytes, list[str]]:
    patched_names = []

    def transform(name, data):
        if not name.endswith(".so") or not needs_patch(data):
            return None
        new_data = patchelf_fix(data, patchelf)
        patched_names.append(name)
        print(f"  patched {label}:{name}")
        return new_data

    return rebuild_zip(payload, transform), patched_names


def patch_aar(src: str, dst: str, patchelf: str) -> None:
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w") as zout:
        for info in zin.infolist():
            data = zin.read(info.filename)
            if (
                info.filename.startswith("jni/")
                and info.filename.endswith("libffmpeg.zip.so")
                and ("/arm64-v8a/" in info.filename or "/x86_64/" in info.filename)
            ):
                data, names = patch_payload(data, patchelf, info.filename)
                print(f"{info.filename}: patched {len(names)} libraries")
            zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            zi.internal_attr = info.internal_attr
            zi.create_system = info.create_system
            zi.flag_bits = info.flag_bits
            zout.writestr(zi, data)


def verify_aar(path: str) -> int:
    failures = 0
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        if bad:
            print("corrupt outer zip entry:", bad)
            failures += 1
        for info in z.infolist():
            if not (info.filename.startswith("jni/") and info.filename.endswith("libffmpeg.zip.so")):
                continue
            payload = z.read(info.filename)
            inner = zipfile.ZipFile(io.BytesIO(payload))
            if inner.testzip():
                print("corrupt payload zip:", info.filename)
                failures += 1
            bad_libs = []
            for name in inner.namelist():
                if not name.endswith(".so"):
                    continue
                data = inner.read(name)
                if parse_phdrs(data) is None or data[4] != 2:
                    continue
                problems = compliance_problems(data)
                if problems:
                    bad_libs.append((name, problems))
            print(f"{info.filename}: {len(bad_libs)} non-compliant 64-bit libs")
            for name, problems in bad_libs:
                print("   BAD", name, problems)
            failures += len(bad_libs)
    return 1 if failures else 0


def main() -> int:
    args = [a for a in sys.argv[1:]]
    explicit_patchelf = None
    if "--patchelf" in args:
        i = args.index("--patchelf")
        explicit_patchelf = args[i + 1]
        del args[i : i + 2]
    if len(args) < 2:
        print(__doc__)
        return 1
    cmd = args[0]
    if cmd == "patch-aar" and len(args) == 3:
        patch_aar(args[1], args[2], find_patchelf(explicit_patchelf))
        return 0
    if cmd == "verify-aar" and len(args) == 2:
        return verify_aar(args[1])
    print(__doc__)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
