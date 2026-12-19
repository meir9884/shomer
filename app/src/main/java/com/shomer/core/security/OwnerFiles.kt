package com.shomer.core.security

import java.io.File

/** Owner-only files under the core state directory: atomic replace, no world bits. */
object OwnerFiles {
    fun restrict(f: File) {
        f.setReadable(false, false)
        f.setReadable(true, true)
        f.setWritable(false, false)
        f.setWritable(true, true)
        f.setExecutable(false, false)
    }

    fun atomicWrite(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        restrict(tmp)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
        restrict(file)
    }
}
