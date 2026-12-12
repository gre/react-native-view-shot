
package fr.greweb.reactnativeviewshot;

import static com.facebook.react.uimanager.common.UIManagerType.FABRIC;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import android.util.DisplayMetrics;
import android.util.Log;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.bridge.UIManager;
import com.facebook.react.bridge.UIManagerListener;
import com.facebook.react.common.annotations.UnstableReactNativeAPI;
import com.facebook.react.uimanager.UIManagerHelper;
import com.facebook.react.uimanager.UIManagerModule;

import java.io.File;
import java.io.FilenameFilter;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import fr.greweb.reactnativeviewshot.ViewShot.Formats;
import fr.greweb.reactnativeviewshot.ViewShot.Results;

public class RNViewShotModule extends NativeRNViewShotSpec {

    private final ReactApplicationContext reactContext;

    private final Executor executor = Executors.newCachedThreadPool();

    public RNViewShotModule(ReactApplicationContext reactContext) {
        super(reactContext);
        this.reactContext = reactContext;
    }

    @Override
    public void invalidate() {
        super.invalidate();
        executor.execute(new CleanTask(getReactApplicationContext()));
    }

    @ReactMethod
    public void releaseCapture(String uri) {
        final String path = Uri.parse(uri).getPath();
        if (path == null) return;
        File file = new File(path);
        if (!file.exists()) return;
        File parent = file.getParentFile();
        if (parent != null && (parent.equals(reactContext.getExternalCacheDir()) || parent.equals(reactContext.getCacheDir()))) {
            file.delete();
        }
    }

    @ReactMethod
    public void captureRef(Double tagFromJs, ReadableMap options, Promise promise) {
        int tag = tagFromJs == null ? -1 : tagFromJs.intValue();
        final ReactApplicationContext context = getReactApplicationContext();
        final DisplayMetrics dm = context.getResources().getDisplayMetrics();

        final String extension = options.getString("format");
        final int imageFormat = "jpg".equals(extension)
                ? Formats.JPEG
                : ("webp".equals(extension) || "webm".equals(extension))
                ? Formats.WEBP
                : "raw".equals(extension)
                ? Formats.RAW
                : Formats.PNG;

        final double quality = options.getDouble("quality");
        final Integer scaleWidth = options.hasKey("width") ? options.getInt("width") : null;
        final Integer scaleHeight = options.hasKey("height") ? options.getInt("height") : null;
        final String resultStreamFormat = options.getString("result");
        final String fileName = options.hasKey("fileName") ? options.getString("fileName") : null;
        final Boolean snapshotContentContainer = options.getBoolean("snapshotContentContainer");
        final boolean handleGLSurfaceView = options.hasKey("handleGLSurfaceViewOnAndroid") && options.getBoolean("handleGLSurfaceViewOnAndroid");

        File outputFile = null;
        try {
            if (Results.TEMP_FILE.equals(resultStreamFormat)) {
                outputFile = createTempFile(getReactApplicationContext(), extension, fileName);
            }

            final Activity activity = context.getCurrentActivity();
            ViewShot viewShot = new ViewShot(
                    tag, extension, imageFormat, quality,
                    scaleWidth, scaleHeight, outputFile, resultStreamFormat,
                    snapshotContentContainer, reactContext, activity, handleGLSurfaceView, promise, executor
            );

            if (BuildConfig.IS_NEW_ARCHITECTURE_ENABLED) {
                UIManager uiManager = UIManagerHelper.getUIManager(context, FABRIC);
                if (uiManager == null) {
                    throw new Exception("Doesn't find valid ui manager");
                }
                runAfterNextMount(uiManager, viewShot);
            } else {
                runInLegacyUIBlock(viewShot);
            }
        } catch (final Throwable ex) {
            if (outputFile != null) {
                outputFile.delete();
            }
            Log.e(NAME, "Failed to snapshot view tag " + tag, ex);
            promise.reject(ViewShot.ERROR_UNABLE_TO_SNAPSHOT, "Failed to snapshot view tag " + tag);
        }
    }

    // Same point the deprecated addUIBlock interop ran at: after the next frame's mount.
    @OptIn(markerClass = UnstableReactNativeAPI.class)
    static void runAfterNextMount(final UIManager uiManager, final ViewShot viewShot) {
        uiManager.addUIManagerEventListener(new UIManagerListener() {
            private boolean done;

            @Override
            public void didDispatchMountItems(@NonNull UIManager manager) {
                if (done) return;
                done = true;
                manager.removeUIManagerEventListener(this);
                viewShot.execute(manager::resolveView);
            }

            @Override
            public void willDispatchViewUpdates(@NonNull UIManager manager) {}

            @Override
            public void willMountItems(@NonNull UIManager manager) {}

            @Override
            public void didMountItems(@NonNull UIManager manager) {}

            @Override
            public void didScheduleMountItems(@NonNull UIManager manager) {}
        });
    }

    // Old architecture only: drop once the react-native floor is >= 0.82.
    @SuppressWarnings("deprecation")
    private void runInLegacyUIBlock(final ViewShot viewShot) {
        final UIManagerModule uiManager = this.reactContext.getNativeModule(UIManagerModule.class);
        uiManager.addUIBlock(nativeViewHierarchyManager ->
                viewShot.execute(nativeViewHierarchyManager::resolveView));
    }

    @ReactMethod
    public void captureScreen(ReadableMap options, Promise promise) {
        captureRef((double) -1, options, promise);
    }

    private static final String TEMP_FILE_PREFIX = "ReactNative-snapshot-image";

    /**
     * Background task that cleans up cache dirs (internal and, if available, external) of snapshot
     * image files. This is run when the module is invalidated (i.e. the React instance is being
     * destroyed).
     */
    private static class CleanTask implements Runnable, FilenameFilter {
        private final File cacheDir;
        private final File externalCacheDir;

        private CleanTask(Context context) {
            cacheDir = context.getCacheDir();
            externalCacheDir = context.getExternalCacheDir();
        }

        @Override
        public void run() {
            try {
                if (null != cacheDir) {
                    cleanDirectory(cacheDir);
                }

                if (externalCacheDir != null) {
                    cleanDirectory(externalCacheDir);
                }
            } catch (final RuntimeException ex) {
                Log.w(NAME, "Failed to clean up snapshot files", ex);
            }
        }

        @Override
        public final boolean accept(File dir, String filename) {
            return filename.startsWith(TEMP_FILE_PREFIX);
        }

        private void cleanDirectory(@NonNull final File directory) {
            final File[] toDelete = directory.listFiles(this);

            if (toDelete != null) {
                for (File file : toDelete) {
                    if (file.delete()) {
                        Log.d(NAME, "deleted file: " + file.getAbsolutePath());
                    }
                }
            }
        }
    }

    /**
     * Create a temporary file in the cache directory on either internal or external storage,
     * whichever is available and has more free space.
     */
    @NonNull
    private File createTempFile(@NonNull final Context context, @NonNull final String ext, String fileName) throws IOException {
        final File externalCacheDir = context.getExternalCacheDir();
        final File internalCacheDir = context.getCacheDir();
        final File cacheDir;

        if (externalCacheDir == null && internalCacheDir == null) {
            throw new IOException("No cache directory available");
        }

        if (externalCacheDir == null) {
            cacheDir = internalCacheDir;
        } else if (internalCacheDir == null) {
            cacheDir = externalCacheDir;
        } else {
            cacheDir = externalCacheDir.getFreeSpace() > internalCacheDir.getFreeSpace() ?
                    externalCacheDir : internalCacheDir;
        }

        final String suffix = "." + ext;
        if (fileName != null) {
            return File.createTempFile(fileName, suffix, cacheDir);
        }
        return File.createTempFile(TEMP_FILE_PREFIX, suffix, cacheDir);
    }
}
