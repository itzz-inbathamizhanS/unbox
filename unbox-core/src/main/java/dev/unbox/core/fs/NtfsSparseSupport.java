package dev.unbox.core.fs;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * OS sparse file hole-punching support:
 * - Windows NTFS/ReFS via Kernel32 DeviceIoControl (FSCTL_SET_SPARSE + FSCTL_SET_ZERO_DATA)
 * - Linux ext4/xfs/btrfs/f2fs/tmpfs via libc fallocate (FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE)
 */
public final class NtfsSparseSupport {
    private static final int FSCTL_SET_SPARSE = 0x000900C4;
    private static final int FSCTL_SET_ZERO_DATA = 0x000980C8;
    private static final int FILE_SHARE_READ_WRITE = 0x00000001 | 0x00000002;
    private static final int GENERIC_READ_WRITE = 0x80000000 | 0x40000000;
    private static final int OPEN_EXISTING = 3;
    private static final long CLUSTER_ALIGN_BYTES = 64L * 1024L;

    private static final String OS_NAME = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean IS_WINDOWS = OS_NAME.contains("win");
    private static final boolean IS_LINUX = OS_NAME.contains("linux");

    private NtfsSparseSupport() {
    }

    public static boolean isWindows() {
        return IS_WINDOWS;
    }

    public static boolean isSparseSupported(Path targetPath) {
        try {
            Path p = targetPath.toAbsolutePath().normalize();
            while (p != null && !Files.exists(p)) {
                p = p.getParent();
            }
            if (p == null) {
                return false;
            }
            FileStore store = Files.getFileStore(p);
            String fsType = store.type().toUpperCase(Locale.ROOT);
            if (IS_WINDOWS) {
                return fsType.contains("NTFS") || fsType.contains("REFS");
            }
            if (IS_LINUX) {
                return fsType.contains("EXT4") || fsType.contains("XFS")
                        || fsType.contains("BTRFS") || fsType.contains("F2FS") || fsType.contains("TMPFS");
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    public static long alignUp(long value) {
        return (value + CLUSTER_ALIGN_BYTES - 1) & ~(CLUSTER_ALIGN_BYTES - 1);
    }

    public static long alignDown(long value) {
        return value & ~(CLUSTER_ALIGN_BYTES - 1);
    }

    public static long getAllocatedBytesOnDisk(Path file) {
        if (!Files.exists(file)) {
            return 0L;
        }
        try {
            if (IS_WINDOWS) {
                IntByReference high = new IntByReference();
                int low = Kernel32Ext.INSTANCE.GetCompressedFileSize(file.toAbsolutePath().toString(), high);
                if (low != -1 || Native.getLastError() == 0) {
                    return (Integer.toUnsignedLong(high.getValue()) << 32) | Integer.toUnsignedLong(low);
                }
            }
            if (IS_LINUX) {
                long physical = linuxAllocatedBytes(file);
                if (physical >= 0) {
                    return physical;
                }
            }
            return Files.size(file);
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * Marks a file sparse and punches zero-data holes across [alignedStart, alignedEnd).
     * Returns the number of aligned bytes requested for deallocation.
     */
    public static long punchHole(Path file, long startOffset, long endOffset) throws IOException {
        long alignedStart = alignUp(Math.max(0L, startOffset));
        long alignedEnd = alignDown(endOffset);
        if (alignedEnd <= alignedStart) {
            return 0L;
        }
        if (IS_LINUX) {
            return punchLinuxHole(file, alignedStart, alignedEnd - alignedStart);
        }
        if (!IS_WINDOWS) {
            return 0L;
        }

        WinNT.HANDLE handle = Kernel32Ext.INSTANCE.CreateFile(
                file.toAbsolutePath().toString(),
                GENERIC_READ_WRITE,
                FILE_SHARE_READ_WRITE,
                null,
                OPEN_EXISTING,
                WinNT.FILE_ATTRIBUTE_NORMAL,
                null
        );
        if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
            throw new IOException("CreateFile failed for sparse punch on " + file + " (err=" + Native.getLastError() + ")");
        }
        try {
            IntByReference bytesReturned = new IntByReference();
            boolean sparseOk = Kernel32Ext.INSTANCE.DeviceIoControl(
                    handle,
                    FSCTL_SET_SPARSE,
                    null,
                    0,
                    null,
                    0,
                    bytesReturned,
                    null
            );
            if (!sparseOk) {
                return 0L;
            }

            FILE_ZERO_DATA_INFORMATION zeroInfo = new FILE_ZERO_DATA_INFORMATION();
            zeroInfo.FileOffset = alignedStart;
            zeroInfo.BeyondFinalZero = alignedEnd;
            zeroInfo.write();

            boolean zeroOk = Kernel32Ext.INSTANCE.DeviceIoControl(
                    handle,
                    FSCTL_SET_ZERO_DATA,
                    zeroInfo.getPointer(),
                    zeroInfo.size(),
                    null,
                    0,
                    bytesReturned,
                    null
            );
            if (!zeroOk) {
                return 0L;
            }
            return alignedEnd - alignedStart;
        } finally {
            Kernel32Ext.INSTANCE.CloseHandle(handle);
        }
    }

    /** st_blocks * 512 via statx(2), whose struct layout is the same on every architecture. -1 if unavailable. */
    private static long linuxAllocatedBytes(Path file) {
        final int AT_FDCWD = -100;
        final int STATX_BLOCKS = 0x400;
        try {
            Memory buf = new Memory(256);
            buf.clear();
            int rc = LinuxStatx.INSTANCE.statx(AT_FDCWD, file.toAbsolutePath().toString(), 0, STATX_BLOCKS, buf);
            if (rc != 0 || (buf.getInt(0) & STATX_BLOCKS) == 0) {
                return -1L;
            }
            return buf.getLong(48) * 512L;
        } catch (UnsatisfiedLinkError e) {
            return -1L;
        }
    }

    private interface LinuxStatx extends com.sun.jna.Library {
        LinuxStatx INSTANCE = Native.load("c", LinuxStatx.class);
        int statx(int dirfd, String pathname, int flags, int mask, Pointer statxbuf);
    }

    private static long punchLinuxHole(Path file, long offset, long length) {
        final int O_RDWR = 2;
        final int FALLOC_FL_KEEP_SIZE = 0x01;
        final int FALLOC_FL_PUNCH_HOLE = 0x02;
        int fd = LinuxLibC.INSTANCE.open(file.toAbsolutePath().toString(), O_RDWR);
        if (fd < 0) {
            return 0L;
        }
        try {
            int rc = LinuxLibC.INSTANCE.fallocate(fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, offset, length);
            return rc == 0 ? length : 0L;
        } finally {
            LinuxLibC.INSTANCE.close(fd);
        }
    }

    private interface LinuxLibC extends com.sun.jna.Library {
        LinuxLibC INSTANCE = Native.load("c", LinuxLibC.class);
        int open(String pathname, int flags);
        int fallocate(int fd, int mode, long offset, long len);
        int close(int fd);
    }

    @Structure.FieldOrder({"FileOffset", "BeyondFinalZero"})
    public static class FILE_ZERO_DATA_INFORMATION extends Structure {
        public long FileOffset;
        public long BeyondFinalZero;
    }

    private interface Kernel32Ext extends StdCallLibrary {
        Kernel32Ext INSTANCE = Native.load("kernel32", Kernel32Ext.class, W32APIOptions.DEFAULT_OPTIONS);

        WinNT.HANDLE CreateFile(
                String lpFileName,
                int dwDesiredAccess,
                int dwShareMode,
                WinBase.SECURITY_ATTRIBUTES lpSecurityAttributes,
                int dwCreationDisposition,
                int dwFlagsAndAttributes,
                WinNT.HANDLE hTemplateFile
        );

        boolean DeviceIoControl(
                WinNT.HANDLE hDevice,
                int dwIoControlCode,
                Pointer lpInBuffer,
                int nInBufferSize,
                Pointer lpOutBuffer,
                int nOutBufferSize,
                IntByReference lpBytesReturned,
                WinBase.OVERLAPPED lpOverlapped
        );

        boolean CloseHandle(WinNT.HANDLE hObject);

        int GetCompressedFileSize(String lpFileName, IntByReference lpFileSizeHigh);
    }
}
