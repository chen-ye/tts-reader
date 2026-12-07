package io.github.chenye.ttsreader;

import android.app.Activity;
import android.app.AppComponentFactory;
import android.content.Intent;

public class TestHostAppComponentFactory extends AppComponentFactory {
    @Override
    public Activity instantiateActivity(ClassLoader cl, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        if ("io.github.chenye.ttsreader.WebViewTestHostActivity".equals(className)) {
            ClassLoader combined = TestHostApp.combinedClassLoader;
            if (combined == null) {
                Throwable initError = TestHostApp.initError;
                String message = initError != null
                    ? "TestHostApp combinedClassLoader initialization failed: " + initError.getMessage()
                    : "TestHostApp combinedClassLoader is null";
                InstantiationException ie = new InstantiationException(message);
                if (initError != null) {
                    ie.initCause(initError);
                }
                throw ie;
            }
            try {
                return (Activity) combined.loadClass(className)
                    .getDeclaredConstructor()
                    .newInstance();
            } catch (Exception e) {
                InstantiationException ie = new InstantiationException(e.getMessage());
                ie.initCause(e);
                throw ie;
            }
        }
        return super.instantiateActivity(cl, className, intent);
    }
}
