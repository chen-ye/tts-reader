package io.github.chenye.ttsreader;

import android.app.Application;
import android.content.Context;
import android.util.Log;
import dalvik.system.PathClassLoader;

public class TestHostApp extends Application {
    private static final String TAG = "TestHostApp";
    public static volatile ClassLoader combinedClassLoader = null;
    public static volatile Throwable initError = null;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Context appCtx = createPackageContext(
                "io.github.chenye.ttsreader",
                CONTEXT_INCLUDE_CODE | CONTEXT_IGNORE_SECURITY
            );
            String nativeLibDir = appCtx.getApplicationInfo().nativeLibraryDir;
            combinedClassLoader = new PathClassLoader(
                getApplicationInfo().sourceDir,
                nativeLibDir,
                appCtx.getClassLoader()
            );
            initError = null;
        } catch (Throwable t) {
            initError = t;
            Log.e(TAG, "Failed to initialize combinedClassLoader for io.github.chenye.ttsreader", t);
        }
    }
}
