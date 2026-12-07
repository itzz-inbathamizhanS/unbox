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
import java.nio.file.Path;
import java.util.Locale;

/**
 * Windows NTFS sparse file control using Kernel32 DeviceIoControl via JNA.
 * Enables punching 64 KB-aligned holes inside an archive on disk to free clusters immediately.
 */
public final class NtfsSparseSupport {
    private static final int FSCTL_SET_SPARSE = 0x000900C4;
    private static final int FSCTL_SET_ZERO_DATA = 0x000980C8;
    private static final int FILE_SHARE_READ_WRITE = 0x00000001 | 0x00000002;
    private static final int GENERIC_READ_WRITE = 0x80000000 | 0x40000000;
    private static final int OPEN_EXISTING = 3;
    private static final long CLUSTER_ALIGN_BYTES = 64L * 1024L;

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private NtfsSparseSupport() {
    }

    public static boolean isWindows() {
        return IS_WINDOWS;
    }

    public static long alignUp(long value) {
        return (value + CLUSTER_ALIGN_BYTES - 1) & ~(CLUSTER_ALIGN_BYTES - 1);
    }

    public static long alignDown(long value) {
        return value & ~(CLUSTER_ALIGN_BYTES - 1);
    }

    /**
     * Marks a file sparse and punches zero-data holes across [alignedStart, alignedEnd).
     * Returns the number of aligned bytes requested for deallocation.
     */
    public static long punchHole(Path file, long startOffset, long endOffset) throws IOException {
        if (!IS_WINDOWS) {
            return 0L;
        }
        long alignedStart = alignUp(Math.max(0L, startOffset));
        long alignedEnd = alignDown(endOffset);
        if (alignedEnd <= alignedStart) {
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
    }
}
