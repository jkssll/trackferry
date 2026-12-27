package com.trackferry.nativeapp.core

import com.google.protobuf.CodedInputStream
import java.io.InputStream

private const val MAX_BYTES = 256 * 1024
private const val MAX_LINES = 32
private const val MAX_CHARS = 8192

/** 系统也可能保留整份进程转储。只读有限的前缀，绝不把原始内容写入日志。 */
internal fun exitTrace(stream: InputStream, native: Boolean): String = stream.use {
    if (native) {
        val input = CodedInputStream.newInstance(it)
        input.setSizeLimit(MAX_BYTES)
        return@use input.crashingThread().take(MAX_CHARS)
    }
    val bytes = ByteArray(MAX_BYTES)
    var used = 0
    while (used < bytes.size) {
        val count = it.read(bytes, used, bytes.size - used)
        if (count <= 0) break
        used += count
    }
    String(bytes, 0, used, Charsets.UTF_8).lineSequence()
        .dropWhile { !it.startsWith("\"main\"") }
        .takeWhile { it.isNotBlank() && (!it.startsWith('"') || it.startsWith("\"main\"")) }
        .take(MAX_LINES).joinToString("\n").take(MAX_CHARS)
}

// AOSP debuggerd/proto/tombstone.proto。只取 tid 对应的 threads 映射和 current_backtrace，
// 跳过寄存器、内存、系统日志和其他线程。字段编号以外的部分交给 protobuf 处理。
private inline fun CodedInputStream.fields(consume: (Int) -> Unit) {
    while (!isAtEnd) {
        val tag = readTag()
        if (tag == 0) break
        consume(tag)
    }
}

private fun CodedInputStream.crashingThread(): String {
    var tid = 0
    fields { tag ->
        when (tag) {
            6 shl 3 -> tid = readUInt32()
            (16 shl 3) + 2 -> {
                val entry = CodedInputStream.newInstance(readByteArray())
                var key = 0
                entry.fields { field ->
                    when (field) {
                        8 -> key = entry.readUInt32()
                        18 -> if (tid != 0 && key == tid) {
                            return CodedInputStream.newInstance(entry.readByteArray()).frames()
                        } else entry.skipField(field)
                        else -> entry.skipField(field)
                    }
                }
            }
            else -> skipField(tag)
        }
    }
    return ""
}

private fun CodedInputStream.frames(): String {
    val lines = mutableListOf<String>()
    fields { tag ->
        if (tag == (4 shl 3) + 2) {
            val frame = CodedInputStream.newInstance(readByteArray())
            var pc = 0L
            var function = ""
            var library = ""
            frame.fields { field ->
                when (field) {
                    8 -> pc = frame.readUInt64()
                    34 -> function = frame.readString().take(180)
                    50 -> library = frame.readString().substringAfterLast('/').take(80)
                    else -> frame.skipField(field)
                }
            }
            lines.add("#${lines.size} pc ${pc.toString(16)} $library $function")
            if (lines.size == MAX_LINES) return lines.joinToString("\n")
        } else skipField(tag)
    }
    return lines.joinToString("\n")
}
