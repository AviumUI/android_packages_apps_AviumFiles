// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

/**
 * JNI bridge to in-process native 7-Zip Format7zF + ZSTD decompression library
 * (`libaviumfiles_archive.so`, packaged via `jni_libs`).
 */
object NativeArchiveBridge {

    private val libraryLoaded: Boolean = try {
        System.loadLibrary("aviumfiles_archive")
        true
    } catch (_: Throwable) {
        false
    }

    val available: Boolean
        get() = libraryLoaded && runCatching { isAvailable() }.getOrDefault(false)

    @JvmStatic
    external fun isAvailable(): Boolean

    @JvmStatic
    external fun nativeZstdDecompressBuffer(input: ByteArray, maxOutputBytes: Long): ByteArray?

    @JvmStatic
    external fun nativeZstdDecompressFile(srcPath: String, dstPath: String): Boolean

    @JvmStatic
    external fun native7zInspect(archivePath: String): Array<String>?

    @JvmStatic
    external fun native7zExtract(
        archivePath: String,
        destDir: String,
        singleEntryPath: String?,
    ): Int
}
