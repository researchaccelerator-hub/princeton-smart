package com.screenlake.recorder.utilities

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipFile {

    fun zip(zipFile: File, files: List<File>) {
        val bufferSize = 2048

        var origin: BufferedInputStream? = null
        val out = ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile)))

        try {
            val data = ByteArray(bufferSize)
            for (file in files) {
                if (file.exists()) {
                    val fileInputStream = FileInputStream(file)
                    origin = BufferedInputStream(fileInputStream, bufferSize)
                    val filePath = file.absolutePath
                    try {
                        val entry = ZipEntry(filePath.substring(filePath.lastIndexOf("/") + 1))
                        out.putNextEntry(entry)
                        var count: Int
                        while (origin.read(data, 0, bufferSize).also { count = it } != -1) {
                            out.write(data, 0, count)
                        }
                    } finally {
                        origin.close()
                    }
                }
            }
        } finally {
            out.close()
        }
    }
}
