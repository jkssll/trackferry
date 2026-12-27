package com.trackferry.nativeapp.core

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExitLogTest {
    @Test fun abnormalExitIsExportedOnceWithoutOtherThreadsOrSecrets() {
        val app = RuntimeEnvironment.getApplication()
        val manager = shadowOf(app.getSystemService(ActivityManager::class.java)!!)
        val trace = """
            "worker" tid=2
              at workerOnly
            "main" prio=5 tid=1 Native
              at onDraw token=sample
            "other" tid=3
              at privateOther
        """.trimIndent()
        fun add(reason: Int, description: String, time: Long) {
            manager.addApplicationExitInfo(ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName).setPid(17).setReason(reason).setDescription(description)
                .setTimestamp(time).setPss(12123).setRss(24321).setStatus(42)
                .setTraceInputStream(trace.byteInputStream()).build())
        }
        add(ApplicationExitInfo.REASON_ANR, "frozen token=sample", 1700000000000)
        add(ApplicationExitInfo.REASON_USER_REQUESTED, "dismissed", 1700000001000)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            repeat(2) {
                DiagLog.init(app)
                val text = DiagLog.exportText()
                assertEquals(1, Regex("frozen").findAll(text).count())
                for (value in listOf("ANR", "12123", "24321", "42", "onDraw"))
                    assertTrue(value, value in text)
                for (value in listOf("dismissed", "sample", "workerOnly", "privateOther"))
                    assertFalse(value, value in text)
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun nativeCrashOnlyExportsCrashingFramesAndCapsTheirCount() {
        val app = RuntimeEnvironment.getApplication()
        fun proto(write: com.google.protobuf.CodedOutputStream.() -> Unit): ByteArray {
            val bytes = java.io.ByteArrayOutputStream()
            com.google.protobuf.CodedOutputStream.newInstance(bytes).apply { write(); flush() }
            return bytes.toByteArray()
        }
        val trace = proto {
            writeUInt32(6, 7)
            for (id in listOf(1, 7)) writeByteArray(16, proto {
                writeUInt32(1, id)
                writeByteArray(2, proto {
                    writeUInt32(1, id)
                    repeat(100) { frame ->
                        writeByteArray(4, proto {
                            writeUInt64(1, 255)
                            writeString(4, "thread${id}Frame$frame")
                            writeString(6, "libdemo.so")
                        })
                    }
                })
            })
        }
        shadowOf(app.getSystemService(ActivityManager::class.java)!!).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder().setProcessName(app.packageName).setPid(17)
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE).setTimestamp(1700000002000)
                .setTraceInputStream(trace.inputStream()).build())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            DiagLog.init(app)
            val text = DiagLog.exportText()
            assertTrue("libdemo.so" in text && "thread7Frame0" in text)
            assertFalse("thread1Frame" in text || "thread7Frame99" in text)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
