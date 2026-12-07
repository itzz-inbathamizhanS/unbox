# Unbox

Zero-overhead streaming download extractor and in-place archive unpacker for Windows, macOS, and Linux.

Unbox solves the **2× disk-space problem** when downloading or extracting archives of any size (`.zip`, `.tar`, `.tar.gz`, `.tar.zst`, `.tar.xz`, `.tar.bz2`, `.7z`, `.rar`, and split archives `.001`):

1. **Stream-Extract From URL (`get` / `list`)**: Peeks at the archive directory over HTTP `Range` requests, lets you preview/pick files, and unpacks straight from network memory to disk—saving **0 bytes** of archive file on disk.
2. **In-Place Shrink Extraction (`unpack` / `check`)**: Extracts archives already on your drive using preflight space checks, reverse tail-truncation (`.zip`), Windows NTFS sparse hole-punching (`FSCTL_SET_ZERO_DATA`), split-volume cleanup, and crash-safe `.unbox-journal` checkpoints.

## Modules

- **`unbox-core`**: Pure Java 21 streaming, archive, NTFS sparse/truncation, preflight, and journal library.
- **`unbox-cli`**: Standalone CLI executable (`unbox`) powered by Picocli + `unbox-core`.
- **`unbox-desktop`**: Standalone Desktop App (`Unbox`) powered by Spring Boot (internal queue) + Swing/FlatLaf (`Eosine Pink` & `Neutral Gray`) + `unbox-core`.

## Quick Start

```powershell
# Build & test all modules
.\mvnw.cmd test

# Run CLI
.\mvnw.cmd -pl unbox-cli -am package
java -jar unbox-cli\target\unbox-cli.jar --help

# Run Desktop App
.\mvnw.cmd -pl unbox-desktop -am spring-boot:run

# Build portable standalone Windows .exe apps (no Java required on user PCs)
powershell -ExecutionPolicy Bypass -File scripts\build-exe.ps1
# Outputs:
#   dist\cli\unbox\unbox.exe
#   dist\desktop\Unbox\Unbox.exe
```
