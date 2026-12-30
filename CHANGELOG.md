# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed

- **Data loss on nearly full Btrfs drives (Linux).** The space check could say yes, and the run then stopped with "No
  space left on device" after part of the archive was gone. Btrfs sets aside free space for itself while files are
  written, so the check now asks for more: a quarter of the drive's size, at most 2 GB, plus 128 MB for archives that
  are not split.
- An archive that shares its data with a copy or a snapshot (Btrfs and XFS on Linux) frees no space when it is
  cleared. The check now asks for room for all the files in that case.
- The check now counts the whole disk blocks that files occupy, which adds up with many small files.
- The amount shown as freed no longer counts some of the space twice.

## [0.2.0] - 2026-12-25

**Update from 0.1.0: it can destroy `.7z` files.** If you must keep using 0.1.0, always choose to keep the archive
(`--keep-archive`) for `.7z` and `.7z.001` files.

### Fixed

- **Data loss with 7z archives.** Extracting a `.7z` or `.7z.001` archive in place could erase parts of the
  archive that were still needed. It happened with archives over about 70 MB (or larger than one volume) that
  start with a folder or an empty file, or that hold several files in one solid block. Version 0.1.0 is affected.
- An archive that cannot be fully extracted (an unsupported compression method, a file that needs a password, or
  a file name this system cannot store) is now refused before anything is erased from it. For ZIP and 7z, the
  extraction used to stop halfway, after part of the archive was gone.
- The free-space check for split ZIP, 7z, split 7z and TAR archives now uses the highest space needed during
  the run. It could say that an archive fits when it did not. For some well-compressed 7z archives it now asks
  for more space than is used.

### Changed

- New desktop design: a new job on the left and all jobs on the right, with a plan that compares the space the
  usual way needs with what Unbox needs.
- Local files are checked for space automatically, and links only on request.
- Clearing a local archive, or cancelling while it is being cleared, asks for confirmation first.
- Finished jobs show warnings and say when the archive was kept.
- The light or dark theme is remembered, and the font and app icons are bundled.

### Known limitations

- 7z archives that use the BCJ2 or PPMd method are not supported and are refused. 7-Zip uses BCJ2 by default for
  Windows programs (`.exe`, `.dll`).

## [0.1.0] - 2026-12-25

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
- In-place shrinking of local archives: tail truncation for ZIP, sparse hole-punching for TAR
  and 7z, and deletion of finished volumes for split `.zip.001` and `.7z.001` archives.
  RAR4 is extracted in full, verified, and only then deleted (it needs free space for the whole
  output). The source is deleted only when the whole archive was selected.
- Passwords for encrypted ZIP (ZipCrypto and AES), 7z and RAR archives.
- RAR5 extraction of local files through an installed 7-Zip or UnRAR. The archive is kept.
- Split TAR volumes are refused for in-place extraction unless `--keep-archive` is given.
- Automatic resume of a dropped HTTP download from the last received byte, when the server
  supports `Range` and sends an `ETag` or `Last-Modified` value (`If-Range` guards the file version).
- Resume of interrupted URL downloads through a `.unbox-journal` checkpoint, including 16 MB
  chunk resume for uncompressed ZIP entries of 32 MB or more. The journal is discarded if the
  remote file's `ETag` or `Last-Modified` value has changed.
- TAR symbolic and hard links are recreated inside the output folder. Unsafe links are skipped
  and reported, and the archive is then kept. File and directory permissions are restored.
- `--debug` option to show stack traces for errors.
- Custom HTTP headers. Credential-like headers are dropped when a redirect leaves the original
  origin.
- HTTP retries with backoff, and a stall timeout (60 s by default,
  `-Dunbox.http.stallTimeoutSeconds`).
- Integrity and safety checks: CRC32 verification of ZIP entries, extraction through temporary
  `.unbox-part` files, a check of extracted files against the archive index before the source is
  deleted, path traversal protection and a free-space preflight.
- Desktop app: drag and drop, file preview and picker, job queue with pause, resume and cancel,
  free-space display, keep-archive option and light and dark themes.
- Packages for Windows (x64), macOS (Apple silicon and Intel) and Linux (x64) with a bundled Java
  runtime, built by `scripts/build-exe.ps1` and `scripts/build-app.sh`.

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
- Split archives cannot be extracted from a URL. Split TAR archives and `.z01` spanned ZIPs are
  not supported, and neither are password-protected split ZIPs.
- TAR has no per-file checksums. RAR4 checksums are checked by the bundled junrar library.
- If the process stops during a TAR download, the next run re-reads the stream from the beginning;
  finished files are not written again. A dropped connection is retried from the last byte
  received when the server supports it.
- The Windows and macOS packages are not code-signed.
