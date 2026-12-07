---
title: 'Unbox: Zero-Overhead Streaming Download Extraction and In-Place Archive Unpacking'
tags:
  - Java
  - data management
  - streaming decompression
  - HTTP range requests
  - sparse files
  - storage optimization
authors:
  - name: Inbathamizhan S
    affiliation: 1
affiliations:
  - name: Independent Researcher
    index: 1
date: 08 December 2026
bibliography: paper.bib
---

# Summary

Modern scientific datasets, machine learning model weights, geospatial imagery, and software distributions routinely exceed 100–200 GB and are distributed in compressed containers (`.zip`, `.tar.gz`, `.tar.zst`, `.7z`, `.rar`, or split multi-part archives). Traditional acquisition workflows follow a *download-then-extract* sequence that imposes a **2×–3× peak storage amplification**: disk capacity must simultaneously accommodate both the downloaded archive container and its uncompressed payload before the archive can be deleted.

**Unbox** is an open-source Java 21 toolkit—comprising a shared core library (`unbox-core`), an independent command-line interface (`unbox-cli`), and a standalone desktop application (`unbox-desktop`)—that eliminates double-storage amplification across both network-acquisition and local-extraction workflows. Over the network, Unbox inspects remote archive tables of contents using RFC 9110 HTTP `Range` requests [@rfc9110] and streams selected entries directly through decompression and CRC32 verification to disk without saving the container. Locally, when an archive already resides on disk under severe free-space constraints, Unbox executes preflight storage verification and extracts files in place via reverse tail-truncation (for indexed ZIP containers) or kernel-level sparse hole-punching (for linear and solid streams).

# Statement of Need

Researchers working on cloud virtual machines, institutional laptops, or shared lab workstations frequently encounter datasets whose uncompressed payload fits comfortably on disk while the combined size of `archive + extracted files` exceeds available storage. Existing tools address only half of this bottleneck:

* **Remote ZIP utilities** such as `unzip-http` [@unziphttp], `remotezip`, and `zipwire` inspect remote `.zip` files via HTTP `Range` requests [@rfc9110], but remain limited strictly to `.zip` format, lack parallel chunk resumption for multi-gigabyte entries, and cannot shrink archives already stored on local disks.
* **Parallel stream decompressors** such as *Rapidgzip* [@knespel2023rapidgzip] accelerate multi-core seeking within gzip streams, but do not address container directory protocols or disk-space reclamation.
* **Local in-place extractors** such as *HatchZip* [@hatchzip] reclaim disk blocks while unpacking local archives via reverse truncation and hole-punching, but operate strictly offline and require downloading the full archive first.

Unbox unifies **network zero-archive streaming** and **filesystem-level in-place reclamation** inside a single modular Java 21 architecture with automated integrity verification and crash-safe resumption.

# Architecture & Implementation

Unbox is organized into three Maven modules sharing zero runtime service coupling (`unbox-cli` and `unbox-desktop` compile `unbox-core` independently):

1. **Network Stream-Extraction (`HttpRangeClient`, `HttpRangeSeekableChannel`, `ZipHandler`, `TarStreamHandler`, `SevenZipHandler`):**
   * Probes remote endpoints via `HEAD` and 1-byte `GET Range` requests [@rfc9110] to detect `Content-Length`, `Accept-Ranges`, and container format.
   * Wraps remote `.zip` and `.7z` archives in a bounded LRU `SeekableByteChannel` and skips per-entry local header scans (`setIgnoreLocalFileHeader(true)`) to read the ZIP Central Directory [@pkware2020appnote] in a small tail fetch.
   * Streams entry payloads continuously over bounded HTTP `Range` streams (using parallel 16 MB chunk channels for large `STORED` files and exponential-backoff retries on transient errors), stages output in `.unbox-part` files, and validates `CRC32` checksums prior to atomic promotion.
2. **Local In-Place Shrink Extraction (`PreflightAnalyzer`, `InPlaceShrinkChannel`, `NtfsSparseSupport`, `SplitSeekableChannel`):**
   * Computes uncompressed payload size, largest single entry, target filesystem sparse capability, and usable free space before modifying any file.
   * For indexed `.zip` files, extracts entries from highest local header offset toward byte zero and invokes `FileChannel.truncate()` after each verified entry.
   * For `.tar.*`, `.7z`, `.rar`, and large single entries, invokes Windows NTFS/ReFS `FSCTL_SET_SPARSE` and `FSCTL_SET_ZERO_DATA` [@msftsparse] (or Linux `fallocate` hole-punching) in 64 KB-aligned clusters behind the read cursor.
   * For multi-part archives (`.001`, `.partN.rar`), stitches parts virtually and deletes completed volumes sequentially.
3. **Crash-Safe Checkpointing (`JournalStore`, `UnboxJournal`):**
   * Atomically persists completed entry names, chunk offsets, and truncation cursors to `.unbox-journal` after flush and verification so interrupted transfers resume without re-fetching completed data.

# Empirical Evaluation

We evaluate Unbox on a reproducible 100 MB ZIP workload (`10 × 10 MB` `STORED` shards; `UnboxBenchmark`) on Windows 11 NTFS (`scripts/run-benchmarks.ps1`), comparing peak storage footprint and network transfer against a traditional download-then-extract baseline (`200.00 MB` peak disk = `100.00 MB` archive + `100.00 MB` output):

| Workload Mode | Wall Time | Network Read | Peak Disk Footprint | Disk Amplification |
| :--- | :---: | :---: | :---: | :---: |
| Traditional Download + Extract (Baseline) | — | 100.00 MB | 200.00 MB | 2.00× |
| Unbox Remote Preview (`listRemote`) | 138 ms | 1.13 KB (0.001%) | 0 B | 0.00× |
| Unbox Selective Stream (`1 of 10` shards) | 273 ms | 10.00 MB | 10.00 MB | 0.10× (CRC32 verified) |
| Unbox Full Remote Stream (`threads=4`) | 460 ms | 100.00 MB | 100.00 MB | 1.00× |
| Unbox Local In-Place Shrink (`extractLocalInPlace`) | 102 ms | 0 B | 110.00 MB | 1.10× (`source_deleted=true`) |

Additionally, testing `unbox list` against an external 208.62 GB (154-entry) remote ZIP container completed Central Directory indexing in ~3 seconds while fetching only 102.90 KB over HTTP `Range`.

# Acknowledgements

We acknowledge the Apache Commons Compress, Picocli, Spring Boot, FlatLaf, and JNA open-source communities whose libraries power components of Unbox.

# References
