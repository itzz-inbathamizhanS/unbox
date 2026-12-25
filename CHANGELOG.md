# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.0] - Unreleased

First release. Requires Java 21 to build.

### Added

- Shared extraction engine (`unbox-core`) used by two independent applications: a command-line
  tool (`unbox-cli`) and a Swing desktop app (`unbox-desktop`).
- CLI commands: `get` (extract from an HTTP/HTTPS URL), `list` (preview a URL or local archive),
  `check` (free-space check that modifies nothing) and `unpack` (extract a local archive,
  shrinking it in place, or leaving it untouched with `--keep-archive`).
- Extraction from a URL without saving the archive: ZIP/Zip64, TAR (plain, gzip, Zstandard, XZ,
  bzip2), 7z (server must support HTTP `Range`) and RAR4.
- Remote preview of ZIP and 7z contents over HTTP `Range`, and a partial preview of TAR archives
  from their first 2 MB.
- Selective extraction of files or folder prefixes (`--only`, or the desktop picker).
- In-place shrinking of local archives: tail truncation for ZIP, sparse hole-punching for TAR,
  7z and RAR4, and deletion of finished volumes for split `.zip.001` and `.7z.001` archives.
  The source is deleted only when the whole archive was selected.
- Passwords for encrypted ZIP (ZipCrypto and AES), 7z and RAR archives.
- RAR5 extraction of local files through an installed 7-Zip or UnRAR.
- Resume of interrupted URL downloads through a `.unbox-journal` checkpoint, including 16 MB
  chunk resume for uncompressed ZIP entries of 32 MB or more. The journal is discarded if the
  remote file's `ETag` or `Last-Modified` value has changed.
- Custom HTTP headers. Credential-like headers are dropped when a redirect leaves the original
  origin.
- HTTP retries with backoff, and a stall timeout (60 s by default,
  `-Dunbox.http.stallTimeoutSeconds`).
- Integrity and safety checks: CRC32 verification of ZIP entries, extraction through temporary
  `.unbox-part` files, a check of extracted files against the archive index before the source is
  deleted, path traversal protection and a free-space preflight.
- Desktop app: drag and drop, file preview and picker, job queue with pause, resume and cancel,
  free-space display, keep-archive option and light and dark themes.
- Windows build script (`scripts/build-exe.ps1`) for portable apps with a bundled Java runtime.

### Known limitations

- **In-place shrinking is not resumable.** Once archive data has been freed, an interrupted run
  (cancel, crash, power loss, full disk) can leave the remaining files unrecoverable. Use
  `--keep-archive` unless you can download the archive again.
- Hole-punching needs NTFS or ReFS on Windows, or ext4, XFS, Btrfs, F2FS or tmpfs on Linux.
  Elsewhere, and when the output is on a different drive from the archive, you need free space
  for the full output.
- RAR5 cannot be extracted from a URL or previewed. Local RAR5 extraction needs 7-Zip or UnRAR,
  does not shrink the archive as it goes, does not support `--only`, and passes any password on
  the external tool's command line.
- Multi-volume RAR (`.partN.rar`) is not reliably supported: the built-in RAR4 reader opens only
  the first volume.
- Split archives cannot be extracted from a URL. Split TAR archives and `.z01` spanned ZIPs are
  not supported, and neither are password-protected split ZIPs.
- TAR symbolic and hard links are skipped.
- TAR has no per-file checksums. RAR entries have no separate CRC32 check by Unbox. ZIP entries
  streamed from a server without `Range` support may not be CRC-checked.
- TAR downloads restart from the beginning of the stream on resume; finished files are not
  written again.
- The Windows executables are not code-signed.
