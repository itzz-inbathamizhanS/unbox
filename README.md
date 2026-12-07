# Unbox

[![License: MIT](https://img.shields.io/badge/License-MIT-D96B8C.svg)](LICENSE)

**Zero-overhead streaming download extractor and in-place archive unpacker for Windows, macOS, and Linux.**

Unbox eliminates the **2× disk-space penalty** when downloading or unpacking archives of any size (`.zip`, `.tar`, `.tar.gz`, `.tar.zst`, `.tar.xz`, `.tar.bz2`, `.7z`, `.rar`, and split volumes `.001` / `.partN.rar`):

1. **Stream-Extract From URL (`get` / `list`)**: Reads only the remote archive index over HTTP `Range` requests, lets you preview & pick files, streams entries continuously (including parallel 16 MB chunk channels for large `STORED` entries with automatic retries), verifies `CRC32`, and writes only extracted files—saving **0 bytes** of archive on disk.
2. **In-Place Shrink Extraction (`unpack` / `check`)**: Unpacks archives already sitting on disk under tight storage limits using preflight filesystem checks, reverse tail-truncation (`.zip`), Windows NTFS/ReFS `FSCTL_SET_ZERO_DATA` & Linux `fallocate` hole-punching, split-part cleanup, and atomic `.unbox-journal` crash-safe checkpoints.

---

## Independent Deliverables

* **`unbox-core`**: Pure Java 21 extraction, HTTP `Range`, sparse hole-punching, preflight, and journaling engine.
* **`unbox-cli`**: Standalone CLI executable (`unbox.exe`) powered by Picocli + `unbox-core`.
* **`unbox-desktop`**: Standalone Desktop App (`Unbox.exe`) powered by embedded Spring Boot queue + Swing/FlatLaf UI themed in **Eosine Pink (`#D96B8C`)** & **Neutral Gray (`#B8BFCF`)**.

---

## Quick Start

### 1. Run Standalone Windows `.exe` Packages (No Java Required on End-User PCs)
```powershell
# Build portable self-contained executables (includes private JVM runtime):
powershell -ExecutionPolicy Bypass -File scripts\build-exe.ps1

# Desktop App:
.\dist\desktop\Unbox\Unbox.exe

# CLI Tool:
.\dist\cli\unbox\unbox.exe --help
.\dist\cli\unbox\unbox.exe list "https://example.com/archive.zip"
.\dist\cli\unbox\unbox.exe get  "https://example.com/archive.zip" -o .\output
.\dist\cli\unbox\unbox.exe check .\huge.zip -o .\output
.\dist\cli\unbox\unbox.exe unpack .\huge.zip -o .\output
```

### 2. Build, Test & Reproduce Benchmarks (Developers)
```powershell
# Run full unit & integration test suite across all 3 modules:
.\mvnw.cmd test

# Run reproducible storage & network amplification benchmark:
powershell -ExecutionPolicy Bypass -File scripts\run-benchmarks.ps1
```

---

## Benchmark Summary (100 MB Workload, 10 × 10 MB Shards)

| Mode | Wall Time | Network Read | Peak Disk Footprint | Amplification |
| :--- | :---: | :---: | :---: | :---: |
| Traditional Download + Extract | — | 100.00 MB | 200.00 MB | 2.00× |
| Unbox Remote Preview (`list`) | 138 ms | 1.13 KB | 0 B | 0.00× |
| Unbox Selective Stream (10%) | 273 ms | 10.00 MB | 10.00 MB | 0.10× (CRC32 verified) |
| Unbox Full Remote Stream | 460 ms | 100.00 MB | 100.00 MB | 1.00× |
| Unbox Local In-Place Shrink | 102 ms | 0 B | 110.00 MB | 1.10× (`source_deleted=true`) |

---

## Research Paper & License

* Draft research manuscript & bibliography: [`paper/paper.md`](paper/paper.md), [`paper/paper.bib`](paper/paper.bib)
* Licensed under the [MIT License](LICENSE).
