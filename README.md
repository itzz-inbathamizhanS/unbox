# Unbox

[![License: MIT](https://img.shields.io/badge/License-MIT-D96B8C.svg)](LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21%20LTS-B8BFCF.svg)](pom.xml)
[![CI](https://img.shields.io/github/actions/workflow/status/itzz-inbathamizhanS/unbox/ci.yml?label=CI&color=2E9E6B)](.github/workflows/ci.yml)

**Zero-overhead streaming download extractor and in-place archive unpacker.**  
Stop needing **2× free disk space** just to download or unpack huge archives.

Unbox solves both halves of the storage wall for archives of **any size** (50 MB to 200+ GB):
1. **Unpack *While* Downloading (`get` / `list`):** Peeks at the file list inside a download link over HTTP `Range`, lets you pick specific files, streams directly through decompression + `CRC32` verification straight to disk, and saves **0 bytes** of `.zip` / `.7z` / `.tar.*`.
2. **Shrink *While* Extracting Local Files (`unpack` / `check`):** Already downloaded a huge archive and have very little free space left? Unbox checks your drive first, then shrinks the archive in real time using **reverse tail-truncation** (`.zip`), **NTFS / Linux sparse hole-punching** (`.tar.*`, `.7z`), or **part-by-part volume cleanup** (`.zip.001`, `.7z.001`) until the archive disappears. RAR is not shrunk: a RAR4 set is extracted in full, verified, and only then deleted, so it needs free space for the whole output; RAR5 is extracted by an installed `7z` or `unrar` and the archive is kept.

---

## Screenshots

### Desktop App: Unboxing a 208 GB Link, With a Space Plan Before It Starts
![Unbox Desktop Light Mode](docs/screenshots/desktop-light.png)

### Desktop App, Dark Mode: Clearing a Local Archive as It Unpacks
![Unbox Desktop Dark Mode](docs/screenshots/desktop-dark.png)

### Choose Files: Pick Only What You Need Before Downloading
![Unbox Preview and Pick Dialog](docs/screenshots/preview-picker.png)

### Standalone CLI (`unbox.exe`)
![Unbox CLI Demo](docs/screenshots/cli-demo.png)

---

## Real-Time Simulation & Performance Proof

Times are the median of five runs of [`scripts/run-simulation.ps1`](scripts/run-simulation.ps1) on GitHub's hosted Windows machines (NTFS, `Java 21.0.13`), using the extraction code of v0.1.0. They are slower than earlier figures for local archives because Unbox now makes sure each file is safely on disk before it frees any of the archive.

![Unbox Peak Disk Comparison Chart](docs/screenshots/benchmark-disk-comparison.png)

| Simulation Scenario | Elapsed Time | Network Read | Traditional Peak Disk (2×) | Unbox Peak Disk | Space Saved | Verified Outcome |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| **1. 100 Mbps Throttled Stream (`80 MB` ZIP)** | 7,047 ms | 80.00 MB | 160.00 MB | **80.00 MB** | **50.0%** | **95.2 Mbps** sustained; `0 B` archive stored; `CRC32` verified |
| **2. Dropout & Chunk Resume (`48 MB` ZIP)** | 868 ms | 32.00 MB (Run 2) | 96.00 MB | **48.00 MB** | **50.0%** | `.unbox-part` persisted; resumed skipping finished 16 MB chunk; `CRC32` verified |
| **3. Selective Remote (`10%` of `100 MB` ZIP)** | 88 ms | 10.00 MB | 200.00 MB | **10.00 MB** | **95.0%** | Preview read only **1.13 KB**; saved **90%** bandwidth |
| **4. Local ZIP Reverse Truncate (`100 MB`)** | 898 ms | 0 B | 200.00 MB | **110.00 MB** | **45.0%** | `REVERSE_TRUNCATE`; `100.00 MB` freed; source deleted |
| **5. Local `TAR.GZ` Hole-Punch (`80 MB`)** | 574 ms | 0 B | 160.02 MB | **84.56 MB** | **47.2%** | Windows `FSCTL_SET_ZERO_DATA` freed `80.02 MB` physical NTFS clusters mid-stream |
| **6. Split `.zip.001`–`.005` Cleanup (`50 MB`)** | 397 ms | 0 B | 100.00 MB | **70.00 MB** | **30.0%** | Volumes deleted progressively; `AllPartsDeleted=true` |

The "traditional" figures are calculated as archive plus output, not measured. The chart above and the files in [`docs/benchmarks`](docs/benchmarks) come from an earlier run on a Windows 11 PC, before v0.1.0. There, scenario 6 peaked at 67.50 MB.

> **Real-world 208.62 GB archive check:** `unbox.exe list` indexed a live 154-entry, **208.62 GB** remote `.zip` URL in **~3 seconds** while downloading only **102.90 KB**.

---

## Supported Formats

| Format | Remote URL Streaming | Remote File Preview | Selective Extraction | Local In-Place Shrink Strategy |
| :--- | :---: | :---: | :---: | :--- |
| **`.zip` / Zip64** | ✅ (`Range` + sequential fallback) | ✅ | ✅ | Reverse tail-truncation + mid-entry sparse punch |
| **`.tar`, `.tar.gz`, `.tgz`** | ✅ (Zero-`Range` stream) | First 2 MB header peek | ✅ | Forward NTFS / Linux sparse hole-punching |
| **`.tar.zst`, `.tar.xz`, `.tar.bz2`** | ✅ (Zero-`Range` stream) | First 2 MB header peek | ✅ | Forward NTFS / Linux sparse hole-punching |
| **`.7z`** | ✅ (HTTP `Range` seekable) | ✅ | ✅ | Forward NTFS / Linux sparse hole-punching. Archives using BCJ2 (the 7-Zip default for Windows programs) or PPMd are not supported and are left untouched |
| **`.rar` (RAR4 & RAR5)** | ✅ (RAR4 stream) | Local RAR4 | ✅ | RAR4: extracted in full, verified, then deleted. RAR5: installed `7z`/`unrar`, archive kept |
| **Split (`.zip.001`, `.7z.001`, `.partN.rar`, `.r00` sets)** | — | ✅ | ✅ | `.zip.001` / `.7z.001`: progressive volume deletion as cursor passes. RAR volumes: deleted only at the end. Split TAR is refused unless `--keep-archive` |

---

## Quick Start

### Option A: Download and Run (No Java Required)

Get the file for your system from the [Releases page](https://github.com/itzz-inbathamizhanS/unbox/releases). Every package bundles its own Java runtime.

| System | Desktop app | Command line |
| :--- | :--- | :--- |
| **Windows (x64)** | `.msi` installer or portable `.zip` | `unbox-cli-…-windows-x64.zip` |
| **macOS (Apple silicon `arm64`, Intel `x64`)** | `.dmg` or `.tar.gz` | `unbox-cli-…-macos-….tar.gz` |
| **Linux (x64)** | `.deb` or `.tar.gz` | `unbox-cli-…-linux-x64.tar.gz` |
| **Any system with Java 21** | | `java -jar unbox-cli-….jar` |

The packages are not code-signed yet, so Windows and macOS ask you to confirm the first launch:

* **Windows:** if "Windows protected your PC" appears, click **More info**, then **Run anyway**.
* **macOS desktop app:** drag Unbox to Applications and open it once, then go to **System Settings > Privacy & Security** and click **Open Anyway**.
* **macOS command line:** run `xattr -dr com.apple.quarantine <extracted folder>`, then start `unbox.app/Contents/MacOS/unbox` inside it.
* **Linux:** run `sudo apt install ./unbox-desktop-…-linux-x64.deb`, or extract a `.tar.gz` and run `bin/Unbox` (desktop) or `bin/unbox` (command line).

You can check a download against `SHA256SUMS.txt` on the same page.

**Build the packages yourself** (needs JDK 21; output goes to `dist/release`):

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-exe.ps1   # Windows
```

```bash
bash scripts/build-app.sh   # macOS or Linux
```

---

### Option B: CLI Cookbook (`unbox.exe`)

```powershell
# 1. Inspect files & sizes inside a remote URL before downloading anything:
unbox list "https://example.com/large-dataset.zip"

# 2. Stream-extract an entire URL straight to disk (0 bytes archive stored):
unbox get "https://example.com/large-dataset.zip" -o D:\Datasets\Out -t 4

# 3. Extract ONLY specific folders or files from a huge remote ZIP:
unbox get "https://example.com/large-dataset.zip" -o D:\Out --only docs/ --only model.bin

# 4. Stream from an authenticated link using custom HTTP headers:
unbox get "https://api.example.com/pack.zip" -o D:\Out -H "Authorization: Bearer YOUR_TOKEN"

# 5. Check whether a local archive fits before modifying anything (safe dry run):
unbox check D:\Downloads\archive.7z -o D:\Extracted

# 6. Unpack & shrink a local archive in place (prompt asks confirmation; add -y for scripts):
unbox unpack D:\Downloads\archive.zip -o D:\Extracted -y

# 7. Extract a password-protected archive:
unbox unpack D:\Downloads\secret.zip -o D:\Out -p "my-password"

# 8. Unpack split multi-part archives (.001, .002, ...), deleting finished parts as it goes:
unbox unpack D:\Downloads\pack.zip.001 -o D:\Out -y
```

---

### Option C: Desktop App Guide (`Unbox.exe`)

1. **Paste a link, or drop an archive** anywhere on the window. **Browse** works too.
2. Set the folder under **Unpack into**.
3. Read the **space plan**. It compares the extra room the usual way needs with what Unbox needs, against the free space on that drive. Local files are checked automatically. For a link, click **Check space**.
4. For a local archive, choose **Clear as it unpacks** (frees space while unpacking, then deletes the archive) or **Keep**.
5. *(Optional)* Open **More options** for a password, the number of connections (1–12), or HTTP headers such as auth tokens and cookies.
6. Click **Unbox**, or **Choose files** to pick individual files. Choosing files always keeps a local archive.
7. Follow progress under **Jobs**, where you can **Pause**, **Resume** or **Cancel**, and **Open folder** when a job is done. The sun or moon button switches between light and dark, and the app remembers your choice.

---

## Troubleshooting & Safety FAQ

* **What if my internet drops at 140 GB?**  
  Unbox writes completed files and 16 MB chunk checkpoints to `.unbox-journal` and stages partial downloads in `.unbox-part`. A dropped connection is retried automatically from the last byte received when the server supports HTTP `Range` and sends an `ETag` or `Last-Modified` header. If the process itself stops, run the exact same command/URL again to resume. Large `STORED` ZIP entries resume at chunk granularity; other ZIP entries restart from the interrupted entry; `.tar.*` streams must be re-read from the start (finished entries are skipped, not re-extracted). If the remote file changed in the meantime (different `ETag`/`Last-Modified`), the journal is discarded and the job restarts from scratch. Credentials in `--header` values are not sent to a different host after a redirect, and a connection that stalls mid-download fails after 60 s (`-Dunbox.http.stallTimeoutSeconds` to change) instead of hanging.
* **What if a file inside my `.zip` gets corrupted on the network?**  
  Every extracted ZIP, 7z and split-ZIP entry is staged in `.unbox-part` and verified against its `CRC32` before it is promoted to its final filename (WinZip-AES entries are authenticated by their HMAC instead). This includes ZIPs streamed from a server without `Range` support. `.tar.*` has no per-entry checksum, so only the compression container's own checks apply, and a `.tar` must reach its end-of-archive marker before its source is deleted. Before any in-place job deletes the rest of the source archive, the extracted files are also checked against the archive's index (existence and size); on a mismatch nothing further is deleted.
* **Is shrinking an archive in place resumable?**  
  **No.** Once archive data has been freed the archive is no longer intact (a ZIP loses its central directory, a `.tar.gz` its stream header). If a shrink is interrupted (cancel, crash, power loss, disk full) the not-yet-extracted remainder may be unrecoverable; Unbox refuses to "resume" such a job and tells you why. If a shrink fails after archive data was freed while a file was being written, the partial output of that file is kept as `*.unbox-partial` instead of being deleted. Extracted files are fsynced before the matching source bytes are freed, but only use in-place shrinking on archives you can re-download, or pass `--keep-archive`. Selective extraction (`--only`) always keeps the archive.
* **Can I shrink `.tar.gz` or `.7z` on a FAT32 or exFAT USB drive?**  
  Windows sparse cluster deallocation (`FSCTL_SET_ZERO_DATA`) requires **NTFS** or **ReFS** (and on Linux requires `ext4`/`xfs`/`btrfs`/`f2fs`). The space check automatically detects filesystem capability and warns you before touching your archive. On `btrfs` it asks for up to 2.1 GB of extra free space, because Btrfs sets some aside for itself.
* **How do I see the full error?**  
  Add `--debug` to any command to print the stack trace of an error. Without it, Unbox prints a one-line message.
* **Why does a 100 Mbps connection show ~11–12 MB/s?**  
  `100 Mbps` (megabits/sec) equals **12.5 MB/s** (megabytes/sec) theoretical maximum. The CLI shows both units (`11.5 MB/s (92.0 Mbps)`) and the desktop app shows MB/s, using a 3-second rolling window.

---

## Build, Test & Reproduce Benchmarks (Developers)

```powershell
# Run full unit & integration test suite (all 3 modules):
.\mvnw.cmd test

# Run the 6-scenario real-time environment simulation & regenerate docs/benchmarks/:
powershell -ExecutionPolicy Bypass -File scripts\run-simulation.ps1

# Run the 100 MB quick benchmark:
powershell -ExecutionPolicy Bypass -File scripts\run-benchmarks.ps1
```

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full module and protocol breakdown.

---

## Research Paper & Citation

A draft research manuscript formatted for the *Journal of Open Source Software (JOSS)* is located at [`paper/paper.md`](paper/paper.md) and [`paper/paper.bib`](paper/paper.bib).

```bibtex
@software{unbox2026,
  author  = {Inbathamizhan S},
  title   = {Unbox: Zero-Overhead Streaming Download Extraction and In-Place Archive Unpacking},
  year    = {2026},
  url     = {https://github.com/itzz-inbathamizhanS/unbox},
  license = {MIT}
}
```

## License

Licensed under the [MIT License](LICENSE).
