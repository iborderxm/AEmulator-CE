#!/usr/bin/env python3
"""Fail unless a qemu-arm binary is static AArch64 ELF64 with 16 KiB alignment."""

import hashlib
import struct
import sys
from pathlib import Path

PT_LOAD = 1
PT_INTERP = 3
PT_DYNAMIC = 2
DT_NULL = 0
DT_NEEDED = 1
EM_AARCH64 = 183
PAGE_SIZE = 16 * 1024


def fail(message: str) -> None:
    raise SystemExit(f"ELF verification failed: {message}")


def checked_slice(data: bytes, offset: int, size: int, description: str) -> bytes:
    if offset < 0 or size < 0 or offset + size > len(data):
        fail(f"{description} lies outside the file")
    return data[offset : offset + size]


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit(f"usage: {sys.argv[0]} <qemu-arm-binary>")
    path = Path(sys.argv[1])
    data = path.read_bytes()
    header_format = "<16sHHIQQQIHHHHHH"
    header_size = struct.calcsize(header_format)
    if len(data) < header_size:
        fail("file is shorter than an ELF64 header")
    (
        ident,
        elf_type,
        machine,
        version,
        _entry,
        phoff,
        _shoff,
        _flags,
        ehsize,
        phentsize,
        phnum,
        _shentsize,
        _shnum,
        _shstrndx,
    ) = struct.unpack_from(header_format, data)
    if ident[:4] != b"\x7fELF":
        fail("bad ELF magic")
    if ident[4] != 2:
        fail(f"EI_CLASS is {ident[4]}, expected ELFCLASS64 (2)")
    if ident[5] != 1:
        fail(f"EI_DATA is {ident[5]}, expected little-endian (1)")
    if ident[6] != 1 or version != 1:
        fail("unsupported ELF identification or header version")
    if machine != EM_AARCH64:
        fail(f"e_machine is {machine}, expected EM_AARCH64 ({EM_AARCH64})")
    if elf_type not in (2, 3):
        fail(f"e_type is {elf_type}, expected ET_EXEC (2) or static ET_DYN (3)")
    if ehsize != header_size:
        fail(f"unexpected ELF header size {ehsize}")
    program_header_size = struct.calcsize("<IIQQQQQQ")
    if phentsize != program_header_size or phnum == 0 or phnum == 0xFFFF:
        fail("missing, extended, or malformed ELF64 program header table")
    checked_slice(data, phoff, phentsize * phnum, "program header table")

    load_segments = []
    dynamic_segments = []
    minimum_alignment = None
    for index in range(phnum):
        values = struct.unpack_from("<IIQQQQQQ", data, phoff + index * phentsize)
        segment_type, _flags, offset, vaddr, _paddr, filesz, memsz, alignment = values
        if segment_type == PT_INTERP:
            fail("PT_INTERP is present; the binary requires a host dynamic loader")
        if segment_type == PT_DYNAMIC:
            checked_slice(data, offset, filesz, f"PT_DYNAMIC segment {index}")
            dynamic_segments.append((offset, filesz))
        if segment_type != PT_LOAD:
            continue
        checked_slice(data, offset, filesz, f"PT_LOAD segment {index}")
        if filesz > memsz:
            fail(f"PT_LOAD segment {index} has p_filesz greater than p_memsz")
        if alignment < PAGE_SIZE or alignment & (alignment - 1):
            fail(
                f"PT_LOAD segment {index} has p_align=0x{alignment:x}; "
                f"expected a power of two of at least 0x{PAGE_SIZE:x}"
            )
        if offset % alignment != vaddr % alignment:
            fail(f"PT_LOAD segment {index} violates p_offset/p_vaddr congruence")
        if offset % PAGE_SIZE != vaddr % PAGE_SIZE:
            fail(f"PT_LOAD segment {index} is not congruent at 16 KiB granularity")
        load_segments.append(index)
        minimum_alignment = alignment if minimum_alignment is None else min(minimum_alignment, alignment)
    if not load_segments:
        fail("no PT_LOAD segments")

    needed_count = 0
    dynamic_entry = struct.Struct("<qQ")
    for offset, filesz in dynamic_segments:
        if filesz % dynamic_entry.size:
            fail("PT_DYNAMIC size is not a multiple of Elf64_Dyn")
        for position in range(offset, offset + filesz, dynamic_entry.size):
            tag, _value = dynamic_entry.unpack_from(data, position)
            if tag == DT_NEEDED:
                needed_count += 1
            if tag == DT_NULL:
                break
        else:
            fail("PT_DYNAMIC segment has no DT_NULL terminator")
    if needed_count:
        fail(f"dynamic segment contains {needed_count} DT_NEEDED entries")

    digest = hashlib.sha256(data).hexdigest()
    print(
        f"verified {path}: ELF64 AArch64, no PT_INTERP, no DT_NEEDED, "
        f"{len(load_segments)} PT_LOAD segments, minimum alignment "
        f"0x{minimum_alignment:x}, sha256 {digest}"
    )


if __name__ == "__main__":
    main()
