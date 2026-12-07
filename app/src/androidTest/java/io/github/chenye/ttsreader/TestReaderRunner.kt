package io.github.chenye.ttsreader

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

class TestReaderRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application {
        return super.newApplication(cl, TestReaderApplication::class.java.name, context)
    }
}
