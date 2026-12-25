# Unbox Architecture & Module Reference

Unbox follows a strictly decoupled, zero-daemon architecture: **`unbox-cli`** and **`unbox-desktop`** are completely independent deliverables that embed **`unbox-core`** at compile time. Neither app requires a shared background service or open localhost port.

## Repository Layout

```text
unbox/
├── .github/workflows/ci.yml       # Cross-platform CI (Windows + Linux, Java 21)
├── pom.xml                        # Parent Maven build (Java 21 LTS)
├── mvnw / mvnw.cmd                # Maven Wrapper 3.3.2
├── LICENSE                        # MIT License
├── README.md                      # Main user & developer guide
│
├── unbox-core/                    # Shared pure-Java 21 extraction & shrink engine
│   ├── archive/                   # UnboxEngine, ZipHandler, TarStreamHandler, SevenZipHandler, RarHandler, Split*
│   ├── fs/                        # NtfsSparseSupport (NTFS FSCTL_SET_ZERO_DATA + Linux fallocate), InPlaceShrinkChannel
│   ├── http/                      # HttpRangeClient (retry/backoff), ResumingInputStream (reconnect via Range + If-Range), HttpRangeSeekableChannel (LRU cache)
│   ├── journal/                   # Atomic .unbox-journal checkpoint persistence
│   ├── model/                     # ArchiveFormat, UnboxOptions, JobControl, PreflightReport, ProgressSnapshot
│   ├── preflight/                 # Free-space & sparse-filesystem analyzer
│   └── test/                      # Unit tests, UnboxBenchmark, UnboxSimulationRunner
│
├── unbox-cli/                     # Independent CLI executable (Picocli + unbox-core)
├── unbox-desktop/                 # Independent Desktop App (Spring Boot queue + Swing/FlatLaf UI)
│
├── docs/
│   ├── ARCHITECTURE.md            # This document
│   ├── benchmarks/                # Reproducible simulation CSV & Markdown reports
│   └── screenshots/               # Desktop Light/Dark, Preview Picker, CLI & Chart PNGs
├── paper/                         # JOSS / JSys manuscript (paper.md, paper.bib)
└── scripts/                       # build-exe.ps1, run-benchmarks.ps1, run-simulation.ps1
```

## Key Design Mechanisms

1. **Single-Pass Remote ZIP Indexing:** `ZipHandler` configures Commons Compress `ZipFile` with `setIgnoreLocalFileHeader(true)` over `HttpRangeSeekableChannel` (256 KB LRU blocks), fetching only the tail Central Directory (~100 KB even on 200+ GB ZIPs) instead of scanning per-file local headers.
2. **Continuous Range Payload Streaming & Parallel `STORED` Chunks:** Rather than issuing thousands of small block reads, `ZipHandler` resolves the 30-byte Local File Header once per entry and opens a continuous `Range` stream (`STORED` directly or `DEFLATED` via `InflaterInputStream`). `STORED` entries ≥ 32 MB stream in resumable 16 MB chunks directly into a `.unbox-part` `FileChannel` and verify `CRC32` before atomic promotion.
3. **In-Place Local Shrink Strategies:**
   * **ZIP:** Reverse tail-truncation (highest `localHeaderOffset` → byte 0, `FileChannel.truncate()` after each verified entry) plus mid-entry NTFS sparse punching for giant individual entries.
   * **TAR / TAR.* / 7z:** Forward sparse hole-punching (`FSCTL_SET_SPARSE` + `FSCTL_SET_ZERO_DATA` on Windows NTFS/ReFS; `fallocate(FALLOC_FL_PUNCH_HOLE)` on Linux) in 64 KB-aligned clusters behind the read cursor.
   * **RAR4:** No hole-punching. `RarHandler` reads the volumes in place through junrar, extracts every entry in full, checks the files against the archive index, and deletes the volumes only after that. **RAR5:** Extracted by an installed 7-Zip or UnRAR; the archive is kept.
   * **Split Volumes (`.zip.001` / `.7z.001`):** Virtual stitched channel that removes completed leading volumes sequentially and records all parts upfront for deterministic final cleanup. Split TAR is refused for in-place extraction unless `--keep-archive` is given.
