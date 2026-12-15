package fr.greweb.reactnativeviewshot;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.StringDef;
import androidx.annotation.VisibleForTesting;

import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ScrollView;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.uimanager.ReactOverflowView;
import com.facebook.react.uimanager.ViewProps;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;

import javax.annotation.Nullable;

import static android.view.View.VISIBLE;

/**
 * Snapshot utility class allow to screenshot a view.
 */
public class ViewShot {
    //region Constants
    /**
     * Tag fort Class logs.
     */
    private static final String TAG = ViewShot.class.getSimpleName();
    /**
     * Error code that we return to RN.
     */
    public static final String ERROR_UNABLE_TO_SNAPSHOT = "E_UNABLE_TO_SNAPSHOT";
    /**
     * pre-allocated output stream size for screenshot. In real life example it will eb around 7Mb.
     */
    private static final int PREALLOCATE_SIZE = 64 * 1024;
    /**
     * ARGB size in bytes.
     */
    private static final int ARGB_SIZE = 4;
    /**
     * Wait timeout for surface view capture.
     */
    private static final int SURFACE_VIEW_READ_PIXELS_TIMEOUT = 5;
    /**
     * Wait timeout (seconds) for the captureScreen window PixelCopy below.
     * Shorter than {@link #SURFACE_VIEW_READ_PIXELS_TIMEOUT}: callers may race
     * the capture (e.g. dismissing the screen), and any failure silently falls
     * back to the view.draw path, so waiting longer only delays an image the
     * fallback would have produced sooner.
     */
    private static final int CAPTURE_SCREEN_PIXEL_COPY_TIMEOUT = 2;
    /**
     * Hard cap (seconds) for blocking the capture executor on the UI
     * thread (mark + view.draw + restore). The capture is rejected with
     * UiThreadBlockTimeoutException when the main looper does not service
     * the posted runnable within this window — preventing capture from
     * hanging forever on a stuck UI thread. Sized to match
     * {@link #SURFACE_VIEW_READ_PIXELS_TIMEOUT} so both UI-thread waits
     * have predictable, consistent behavior.
     */
    private static final long UI_THREAD_BLOCK_TIMEOUT_SECONDS = 5;

    @SuppressWarnings("WeakerAccess")
    @IntDef({Formats.JPEG, Formats.PNG, Formats.WEBP, Formats.RAW})
    public @interface Formats {
        int JPEG = 0; // Bitmap.CompressFormat.JPEG.ordinal();
        int PNG = 1;  // Bitmap.CompressFormat.PNG.ordinal();
        int WEBP = 2; // Bitmap.CompressFormat.WEBP.ordinal();
        int RAW = -1;
    }

    /**
     * Maps a {@link Formats} value (other than RAW) to the bitmap compress format. WEBP keeps the
     * behavior of the deprecated {@code CompressFormat.WEBP}: lossless at quality 100, lossy
     * otherwise.
     */
    @SuppressWarnings("deprecation")
    static Bitmap.CompressFormat compressFormat(@Formats final int format, final int quality) {
        switch (format) {
            case Formats.RAW:
                throw new IllegalArgumentException("RAW captures are not compressed");
            case Formats.JPEG:
                return Bitmap.CompressFormat.JPEG;
            case Formats.WEBP:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    return quality >= 100
                            ? Bitmap.CompressFormat.WEBP_LOSSLESS
                            : Bitmap.CompressFormat.WEBP_LOSSY;
                }
                return Bitmap.CompressFormat.WEBP;
            default:
                return Bitmap.CompressFormat.PNG;
        }
    }

    /**
     * Supported Output results.
     */
    @StringDef({Results.BASE_64, Results.DATA_URI, Results.TEMP_FILE, Results.ZIP_BASE_64})
    public @interface Results {
        /**
         * Save screenshot as temp file on device.
         */
        String TEMP_FILE = "tmpfile";
        /**
         * Base 64 encoded image.
         */
        String BASE_64 = "base64";
        /**
         * Zipped RAW image in base 64 encoding.
         */
        String ZIP_BASE_64 = "zip-base64";
        /**
         * Base64 data uri.
         */
        String DATA_URI = "data-uri";
    }
    //endregion

    //region Static members
    /**
     * Image output buffer used as a source for base64 encoding
     */
    private static final ThreadLocal<byte[]> outputBuffer = new ThreadLocal<byte[]>() {
        @Override
        protected byte[] initialValue() {
            return new byte[PREALLOCATE_SIZE];
        }
    };
    //endregion

    //region Class members
    private final int tag;
    private final String extension;
    @Formats
    private final int format;
    private final double quality;
    private final Integer width;
    private final Integer height;
    private final File output;
    @Results
    private final String result;
    private final Promise promise;
    private final Boolean snapshotContentContainer;
    @SuppressWarnings({"unused", "FieldCanBeLocal"})
    private final ReactApplicationContext reactContext;
    private final boolean handleGLSurfaceView;
    private final Activity currentActivity;
    private final Executor executor;
    //endregion

    //region Constructors
    @SuppressWarnings("WeakerAccess")
    public ViewShot(
            final int tag,
            final String extension,
            @Formats final int format,
            final double quality,
            @Nullable Integer width,
            @Nullable Integer height,
            final File output,
            @Results final String result,
            final Boolean snapshotContentContainer,
            final ReactApplicationContext reactContext,
            final Activity currentActivity,
            final boolean handleGLSurfaceView,
            final Promise promise,
            final Executor executor) {
        this.tag = tag;
        this.extension = extension;
        this.format = format;
        this.quality = quality;
        this.width = width;
        this.height = height;
        this.output = output;
        this.result = result;
        this.snapshotContentContainer = snapshotContentContainer;
        this.reactContext = reactContext;
        this.currentActivity = currentActivity;
        this.handleGLSurfaceView = handleGLSurfaceView;
        this.promise = promise;
        this.executor = executor;
    }
    //endregion

    public interface ViewResolver {
        @Nullable View resolveView(int reactTag);
    }

    //region Implementation
    public void execute(@NonNull final ViewResolver viewResolver) {
        final View view;

        try {
            if (tag == -1) {
                view = currentActivity.getWindow().getDecorView().findViewById(android.R.id.content);
            } else {
                view = viewResolver.resolveView(tag);
            }
        } catch (final Throwable ex) {
            // currentActivity / getWindow() may be null when the app is
            // backgrounded, and resolveView can throw on stale tags. Catch
            // here so we reject the promise instead of crashing the
            // UIManager queue.
            Log.e(TAG, "Failed to resolve view for snapshot", ex);
            final String detail = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            rejectCapture("Failed to resolve view for snapshot: " + detail, ex);
            return;
        }

        if (view == null) {
            Log.e(TAG, "No view found with reactTag: " + tag, new AssertionError());
            rejectCapture("No view found with reactTag: " + tag, null);
            return;
        }

        final Runnable capture = new Runnable () {
            @Override
            public void run() {
                try {
                    if (Results.TEMP_FILE.equals(result) && Formats.RAW == format) {
                        saveToRawFileOnDevice(view);
                    } else if (Results.TEMP_FILE.equals(result) && Formats.RAW != format) {
                        saveToTempFileOnDevice(view);
                    } else if (Results.BASE_64.equals(result) || Results.ZIP_BASE_64.equals(result)) {
                        saveToBase64String(view);
                    } else if (Results.DATA_URI.equals(result)) {
                        saveToDataUriString(view);
                    }
                } catch (final Throwable ex) {
                    Log.e(TAG, "Failed to capture view snapshot", ex);
                    final String detail = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                    rejectCapture("Failed to capture view snapshot: " + detail, ex);
                }
            }
        };
        try {
            executor.execute(capture);
        } catch (RejectedExecutionException ex) {
            rejectCapture("Capture executor rejected the snapshot", ex);
        }
    }

    private void rejectCapture(final String message, @Nullable final Throwable cause) {
        if (output != null) output.delete();
        if (cause == null) {
            promise.reject(ERROR_UNABLE_TO_SNAPSHOT, message);
        } else {
            promise.reject(ERROR_UNABLE_TO_SNAPSHOT, message, cause);
        }
    }

    private void saveToTempFileOnDevice(@NonNull final View view) throws IOException {
        final FileOutputStream fos = new FileOutputStream(output);
        captureView(view, fos);

        promise.resolve(Uri.fromFile(output).toString());
    }

    private void saveToRawFileOnDevice(@NonNull final View view) throws IOException {
        final String uri = Uri.fromFile(output).toString();

        try (final FileOutputStream fos = new FileOutputStream(output)) {
            final ReusableByteArrayOutputStream os = new ReusableByteArrayOutputStream(outputBuffer.get());
            final Point size = captureView(view, os);

            // Keep the grown buffer for the next capture on this worker.
            outputBuffer.set(os.innerBuffer());
            final int length = os.size();
            final String resolution = String.format(Locale.US, "%d:%d|", size.x, size.y);

            fos.write(resolution.getBytes(Charset.forName("US-ASCII")));
            fos.write(os.innerBuffer(), 0, length);
        }

        promise.resolve(uri);
    }

    private void saveToDataUriString(@NonNull final View view) throws IOException {
        final ReusableByteArrayOutputStream os = new ReusableByteArrayOutputStream(outputBuffer.get());
        captureView(view, os);

        outputBuffer.set(os.innerBuffer());
        final int length = os.size();

        final String data = Base64.encodeToString(os.innerBuffer(), 0, length, Base64.NO_WRAP);

        // correct the extension if JPG
        final String imageFormat = "jpg".equals(extension) ? "jpeg"
                : "webm".equals(extension) ? "webp" : extension;

        promise.resolve("data:image/" + imageFormat + ";base64," + data);
    }

    private void saveToBase64String(@NonNull final View view) throws IOException {
        final boolean isRaw = Formats.RAW == this.format;
        final boolean isZippedBase64 = Results.ZIP_BASE_64.equals(this.result);

        final ReusableByteArrayOutputStream os = new ReusableByteArrayOutputStream(outputBuffer.get());
        final Point size = captureView(view, os);

        // in case of buffer grow that will be a new array with bigger size
        outputBuffer.set(os.innerBuffer());
        final int length = os.size();
        final String resolution = String.format(Locale.US, "%d:%d|", size.x, size.y);
        final String header = (isRaw ? resolution : "");
        final String data;

        if (isZippedBase64) {
            final Deflater deflater = new Deflater();
            try {
                deflater.setInput(os.innerBuffer(), 0, length);
                deflater.finish();

                final ReusableByteArrayOutputStream zipped = new ReusableByteArrayOutputStream(new byte[32]);
                byte[] buffer = new byte[1024];
                while (!deflater.finished()) {
                    int count = deflater.deflate(buffer);
                    zipped.write(buffer, 0, count);
                }

                data = header + Base64.encodeToString(zipped.innerBuffer(), 0, zipped.size(), Base64.NO_WRAP);
            } finally {
                deflater.end();
            }
        } else {
            data = header + Base64.encodeToString(os.innerBuffer(), 0, length, Base64.NO_WRAP);
        }

        promise.resolve(data);
    }

    static void markSubtreeAlphaLayers(@NonNull final View v,
                                       @NonNull final List<View> tracked) {
        if (v instanceof ViewGroup) {
            final ViewGroup group = (ViewGroup) v;
            final float alpha = v.getAlpha();
            // Layering allocates an offscreen bitmap per affected group, so we
            // narrow the condition:
            //  - childCount > 1: the bug only manifests when a translucent
            //    parent has multiple children whose individual alphas blend
            //    instead of the subtree being composed first.
            //  - hasOverlappingRendering(): if the view itself reports it
            //    cannot have overlapping content, alpha can be applied to
            //    each child directly with the correct result, no layer
            //    needed. (Default for ViewGroup is true, but custom views
            //    may override.)
            //  - LAYER_TYPE_NONE: a view that already has a layer type may
            //    also carry a layer Paint we cannot read back, so flipping
            //    it would risk losing that paint on restore. Only tracking
            //    LAYER_TYPE_NONE views means we always restore back to NONE.
            if (alpha > 0f && alpha < 1f
                    && group.getChildCount() > 1
                    && v.hasOverlappingRendering()
                    && v.getLayerType() == View.LAYER_TYPE_NONE) {
                tracked.add(v);
                v.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            }
            for (int i = 0; i < group.getChildCount(); i++) {
                markSubtreeAlphaLayers(group.getChildAt(i), tracked);
            }
        }
    }

    /**
     * Force a synchronous measure + layout pass at the given size, preserving
     * the view's existing position. Used by the snapshotContentContainer path
     * to expand a ScrollView to its full content size before drawing and to
     * restore it afterwards.
     */
    static void forceExactLayout(@NonNull final View v, final int width, final int height) {
        v.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        v.layout(v.getLeft(), v.getTop(), v.getLeft() + width, v.getTop() + height);
    }

    static final class UiThreadBlockTimeoutException extends RuntimeException {
        UiThreadBlockTimeoutException(String message) {
            super(message);
        }
    }

    /**
     * Runnable that receives a cancellation flag set by the caller when its
     * blocking wait has already expired, so the task can short-circuit
     * before doing expensive work on the UI thread.
     */
    private interface CancellableUiTask {
        void run(@NonNull AtomicBoolean cancelled);
    }

    // State machine for the posted UI runnable. STATE_QUEUED is the start
    // state; STATE_RUNNING is set by the runnable on entry; STATE_DONE is
    // set either by the runnable on exit or by the caller on timeout when
    // it CAS-promotes a still-queued task. The CAS contest between the
    // caller (timeout path) and the runnable (entry) ensures exactly one
    // side wins ownership: caller wins → task is dequeued/aborted and
    // bitmap can be cleaned up immediately; runnable wins → task executes
    // and owns its own cleanup via the cancellation handoff.
    private static final int STATE_QUEUED = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_DONE = 2;

    private static void runOnUiThreadBlocking(
            @NonNull final CancellableUiTask task,
            @NonNull final AtomicBoolean uiTaskFinished) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                task.run(cancelled);
            } finally {
                uiTaskFinished.set(true);
            }
            return;
        }
        final AtomicInteger state = new AtomicInteger(STATE_QUEUED);
        final AtomicReference<Throwable> uiTaskError = new AtomicReference<>();
        final Handler handler = new Handler(Looper.getMainLooper());
        final CountDownLatch latch = new CountDownLatch(1);
        final Runnable wrapped = new Runnable() {
            @Override
            public void run() {
                // Lose the CAS if the caller already promoted us to DONE
                // on timeout — in that case the bitmap may already have
                // been pooled, so skip the body to avoid drawing into it.
                if (!state.compareAndSet(STATE_QUEUED, STATE_RUNNING)) {
                    latch.countDown();
                    return;
                }
                try {
                    task.run(cancelled);
                } catch (Throwable t) {
                    // Capture and rethrow on the caller thread instead of
                    // letting the exception propagate to the UI thread's
                    // uncaught handler (which would crash the app).
                    uiTaskError.set(t);
                } finally {
                    state.set(STATE_DONE);
                    uiTaskFinished.set(true);
                    latch.countDown();
                }
            }
        };
        if (!handler.post(wrapped)) {
            // The task will never run, so signal "finished" to the caller
            // (its outer finally is then free to clean up the bitmap
            // immediately rather than waiting for a UI handoff that
            // can't happen).
            uiTaskFinished.set(true);
            throw new RuntimeException("Failed to post task to UI thread (looper exiting?)");
        }

        // Wait until the UI task has run. Cap with a hard timeout (throws
        // on expiry) so a stuck main thread cannot hang capture forever.
        // On expiry we:
        //  - flip the cancellation flag so a running task can short-circuit
        //  - call removeCallbacks to dequeue an unstarted post
        //  - CAS QUEUED→DONE: if we win, the task hadn't started and the
        //    runnable will skip if it later races dispatch, so the caller
        //    can pool the bitmap immediately; if we lose, the task is
        //    in flight and its own finally will hand off cleanup.
        // Keep waiting through interrupts so we don't return successfully
        // before the task ran.
        boolean interrupted = false;
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(UI_THREAD_BLOCK_TIMEOUT_SECONDS);
        try {
            while (true) {
                final long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    cancelled.set(true);
                    handler.removeCallbacks(wrapped);
                    if (state.compareAndSet(STATE_QUEUED, STATE_DONE)) {
                        uiTaskFinished.set(true);
                    }
                    final String msg = "Timed out waiting for UI thread after "
                        + UI_THREAD_BLOCK_TIMEOUT_SECONDS + "s";
                    Log.e(TAG, msg);
                    throw new UiThreadBlockTimeoutException(msg);
                }
                try {
                    if (latch.await(remaining, TimeUnit.NANOSECONDS)) {
                        final Throwable err = uiTaskError.get();
                        if (err != null) {
                            if (err instanceof RuntimeException) throw (RuntimeException) err;
                            if (err instanceof Error) throw (Error) err;
                            throw new RuntimeException(err);
                        }
                        return;
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @NonNull
    static List<View> getAllChildren(@NonNull final View v) {
        return getAllChildren(v, Collections.<View>emptySet());
    }

    @NonNull
    static List<View> getAllChildren(@NonNull final View v, @NonNull final Set<View> maskedNodes) {
        final ArrayList<View> result = new ArrayList<>();
        collectChildren(v, result, maskedNodes);
        return result;
    }

    private static void collectChildren(
            @NonNull final View v,
            @NonNull final List<View> result,
            @NonNull final Set<View> maskedNodes) {
        if (maskedNodes.contains(v)) {
            return;
        }
        if (!(v instanceof ViewGroup)) {
            result.add(v);
        } else {
            final ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectChildren(group.getChildAt(i), result, maskedNodes);
            }
        }
    }

    /**
     * Wrap {@link #captureViewImpl(View, OutputStream)} call and on end close output stream.
     */
    private Point captureView(@NonNull final View view, @NonNull final OutputStream os) throws IOException {
        try {
            return captureViewImpl(view, os);
        } finally {
            os.close();
        }
    }

    /**
     * Screenshot a view and return the captured bitmap.
     *
     * @param view the view to capture
     * @return screenshot resolution, Width * Height
     */
    private Point captureViewImpl(@NonNull final View view, @NonNull final OutputStream os) {
        // captureScreen (tag == -1) on API 26+: prefer a window snapshot via
        // PixelCopy so TextureView/SurfaceView content keeps the compositor's
        // z-order instead of being repainted on top by the child-overlay walk
        // below (#492, #150). Any failure returns null and silently falls
        // through to the existing view.draw path.
        if (useWindowPixelCopy()) {
            final List<MaskInfo> screenMasks = new ArrayList<>();
            final Bitmap windowBitmap = tryPixelCopyCaptureScreen(view, screenMasks);
            if (windowBitmap != null) {
                // Masks first, so a window above covers them as it covers the views under them.
                drawMasks(new Canvas(windowBitmap), screenMasks);
                drawWindowsAbove(windowBitmap, view);
                return encodeWindowBitmap(windowBitmap, os);
            }
        }
        // All view-state reads and the bitmap allocation happen inside the
        // UI runnable below to avoid a race with concurrent captures of the
        // same view: another capture's mark/expand window could otherwise
        // be observed here on the background thread, causing oversized
        // bitmap allocation (and a blank tail when this capture's draw
        // later runs at the restored size). Posting through the UI thread
        // serialises captures of the same view, so each one allocates and
        // draws at a consistent size.
        final AtomicReference<Bitmap> originalBitmapRef = new AtomicReference<>();
        final AtomicReference<Canvas> canvasRef = new AtomicReference<>();
        final AtomicReference<Point> resolutionRef = new AtomicReference<>();
        // Recycling canvas/SurfaceView bitmaps is split between the caller and
        // the UI runnable via CAS (`getAndSet(null)`) so neither thread ever
        // returns a bitmap to the pool while the UI thread may still be drawing.
        final AtomicReference<Bitmap> originalToRecycle = new AtomicReference<>();
        final AtomicReference<Collection<Bitmap>> svToRecycle = new AtomicReference<>();
        final AtomicBoolean uiTaskFinished = new AtomicBoolean(true);
        Bitmap bitmap = null;
        Bitmap originalBitmap = null;
        try {
            final Paint paint = new Paint();
            paint.setAntiAlias(true);
            paint.setFilterBitmap(true);
            paint.setDither(true);

            final Map<SurfaceView, Bitmap> surfaceBitmaps = handleGLSurfaceView
                    ? captureSurfaceViews(view)
                    : Collections.emptyMap();
            if (!surfaceBitmaps.isEmpty()) {
                svToRecycle.set(surfaceBitmaps.values());
            }

            // Uncomment next line if you want to wait attached android studio debugger:
            //   Debug.waitForDebugger();

            // Force every translucent ViewGroup to render as a single offscreen
            // bitmap so view.draw() composites the subtree opaquely and applies
            // the alpha once at the end. Without this, ViewGroup.dispatchDraw on
            // a software canvas blends each child individually, which makes
            // overlapping children under a translucent parent show through each
            // other instead of being treated as one composited layer.
            //
            // Run mark + draw + restore atomically on the UI thread so:
            //  - setLayerType mutations happen on the thread that owns the view
            //  - restore is always paired with mark within the same task (even
            //    if the caller times out waiting on us, the queued task still
            //    runs end-to-end, never leaving the live UI in the forced-
            //    software state)
            //  - the live UI never observes a half-applied state between mark
            //    and restore.
            // Tradeoff: view.draw() runs on the UI thread, so a large hierarchy
            // can briefly stall rendering (frame drops) for the duration of the
            // capture; we accept that over the alternative of an unpaired-mark
            // window mutating the live tree.
            uiTaskFinished.set(false);
            runOnUiThreadBlocking(new CancellableUiTask() {
                @Override
                public void run(@NonNull AtomicBoolean cancelled) {
                    Bitmap allocatedBitmap = null;
                    try {
                        if (cancelled.get()) return;
                        // Read the view's current size on the UI thread, after
                        // any in-flight capture has restored its layout (the
                        // UI thread is single-threaded so we cannot observe a
                        // partial mark/expand from another capture).
                        final int viewWidth = view.getWidth();
                        final int viewHeight = view.getHeight();
                        if (viewWidth <= 0 || viewHeight <= 0) {
                            throw new RuntimeException(
                                "Impossible to snapshot the view: view is invalid");
                        }

                        final List<View> alphaLayered = new ArrayList<>();
                        // Mirror iOS snapshotContentContainer behaviour: temporarily
                        // resize the ScrollView to its full content height and force
                        // a measure/layout pass so that children below the visible
                        // viewport are no longer clipped out by the ScrollView's own
                        // bounds. Without this, view.draw() on the expanded canvas
                        // still skips off-screen children because ScrollView clips
                        // its dispatchDraw to its own dimensions.
                        //
                        // FlatList caveat: virtualization (removeClippedSubviews,
                        // windowSize) means off-screen items may not be mounted
                        // and therefore cannot be drawn. To capture full content
                        // from a FlatList, set removeClippedSubviews={false} and
                        // a windowSize large enough to render everything, or use
                        // ScrollView for content under a few hundred items.
                        // TODO: HorizontalScrollView does not extend ScrollView,
                        // so it isn't covered here. iOS's UIScrollView check
                        // covers both axes; we'd need to widen this guard +
                        // expand width instead of height for the horizontal
                        // case to reach parity.
                        final ScrollView scrollView =
                            (snapshotContentContainer && view instanceof ScrollView)
                                ? (ScrollView) view : null;
                        if (snapshotContentContainer && scrollView == null) {
                            // Non-ScrollView refs with snapshotContentContainer:true
                            // can't be expanded; fall back to the visible bounds
                            // rather than throwing a ClassCastException.
                            Log.w(TAG, "snapshotContentContainer requested but ref is not a "
                                + "ScrollView (got " + view.getClass().getName()
                                + "); capturing the visible bounds instead.");
                        }
                        int captureHeight = viewHeight;
                        if (scrollView != null) {
                            int totalChildHeight = 0;
                            for (int i = 0; i < scrollView.getChildCount(); i++) {
                                totalChildHeight += scrollView.getChildAt(i).getHeight();
                            }
                            if (totalChildHeight > 0) {
                                captureHeight = totalChildHeight;
                            }
                        }
                        resolutionRef.set(new Point(viewWidth, captureHeight));
                        allocatedBitmap = getBitmapForScreenshot(viewWidth, captureHeight);
                        originalBitmapRef.set(allocatedBitmap);
                        originalToRecycle.set(allocatedBitmap);
                        final Canvas c = new Canvas(allocatedBitmap);
                        canvasRef.set(c);

                        final ViewGroup.LayoutParams savedLayoutParams =
                            scrollView != null ? scrollView.getLayoutParams() : null;
                        // Capture the original LayoutParams width/height so we
                        // restore special values like MATCH_PARENT/WRAP_CONTENT
                        // exactly — not the resolved pixel size — to avoid
                        // permanently freezing the ScrollView at pixel dims
                        // after capture.
                        final int savedLpWidth =
                            savedLayoutParams != null ? savedLayoutParams.width : 0;
                        final int savedLpHeight =
                            savedLayoutParams != null ? savedLayoutParams.height : 0;
                        final int savedScrollX = scrollView != null ? scrollView.getScrollX() : 0;
                        final int savedScrollY = scrollView != null ? scrollView.getScrollY() : 0;
                        try {
                            if (scrollView != null) {
                                if (savedLayoutParams != null) {
                                    // Mutate width/height in place on the live
                                    // LayoutParams (they are restored below).
                                    // Using requestLayout would schedule the
                                    // change asynchronously; we need it to take
                                    // effect synchronously before view.draw().
                                    savedLayoutParams.width = viewWidth;
                                    savedLayoutParams.height = captureHeight;
                                    scrollView.setLayoutParams(savedLayoutParams);
                                }
                                scrollView.scrollTo(0, 0);
                                // Force a synchronous measure + layout pass at
                                // the expanded size so dispatchDraw's clip rect
                                // covers the full content.
                                forceExactLayout(scrollView, viewWidth, captureHeight);
                            }
                            final List<MaskInfo> maskInfos = new ArrayList<>();
                            final Set<View> maskedNodes = new HashSet<>();
                            collectMaskViews(view, view, maskInfos, maskedNodes);
                            markSubtreeAlphaLayers(view, alphaLayered);
                            view.draw(c);
                            compositeDeferredViews(c, view, paint, surfaceBitmaps, maskedNodes);
                            drawMasks(c, maskInfos);
                        } finally {
                            for (View v : alphaLayered) {
                                v.setLayerType(View.LAYER_TYPE_NONE, null);
                            }
                            if (scrollView != null) {
                                if (savedLayoutParams != null) {
                                    // Restore the original LayoutParams values
                                    // (which may be MATCH_PARENT, WRAP_CONTENT
                                    // or a pixel size) so the live tree returns
                                    // to its prior layout policy.
                                    savedLayoutParams.width = savedLpWidth;
                                    savedLayoutParams.height = savedLpHeight;
                                    scrollView.setLayoutParams(savedLayoutParams);
                                }
                                forceExactLayout(scrollView, viewWidth, viewHeight);
                                scrollView.scrollTo(savedScrollX, savedScrollY);
                            }
                        }
                    } finally {
                        // Publish completion before the final cancellation read.
                        // Otherwise a timeout between this read and the wrapper's
                        // completion signal leaves neither thread owning cleanup.
                        uiTaskFinished.set(true);
                        // Only own the recycle when the caller has abandoned us
                        // (timed out): otherwise the caller is still alive and
                        // will keep using the bitmap for child overlays, scale
                        // and compression — recycling here would return a live
                        // bitmap to the pool. The caller's own finally CAS-
                        // recycles at the end of captureViewImpl.
                        if (cancelled.get()) {
                            recycleBitmaps(svToRecycle);
                            if (allocatedBitmap != null) {
                                final Bitmap toRecycle = originalToRecycle.getAndSet(null);
                                if (toRecycle != null) recycleBitmap(toRecycle);
                            }
                        }
                    }
                }
            }, uiTaskFinished);

            // The UI task ran successfully (otherwise runOnUiThreadBlocking
            // would have thrown). Pull out what it produced.
            originalBitmap = originalBitmapRef.get();
            bitmap = originalBitmap;
            final Canvas c = canvasRef.get();
            final Point resolution = resolutionRef.get();
            if (originalBitmap == null || c == null || resolution == null) {
                // Defensive: cancellation path or unexpected state.
                throw new RuntimeException("Impossible to snapshot the view: capture aborted");
            }
            final int w = resolution.x;
            final int h = resolution.y;

            // captureScreen comes here when it has no window copy (below Android 8, with
            // handleGLSurfaceViewOnAndroid, or when the copy failed), so add the windows here too.
            if (tag == -1) drawWindowsAbove(originalBitmap, view);

            if (width != null && height != null && (width != w || height != h)) {
                final Bitmap scaledBitmap = Bitmap.createScaledBitmap(bitmap, width, height, true);
                // We reached here so runOnUiThreadBlocking returned successfully
                // — the original bitmap is no longer in use by the UI thread.
                // CAS-recycle it; if the UI runnable's finally already won the
                // race we just get null back.
                final Bitmap toRecycle = originalToRecycle.getAndSet(null);
                if (toRecycle != null) recycleBitmap(toRecycle);
                bitmap = scaledBitmap;
                resolution.x = bitmap.getWidth();
                resolution.y = bitmap.getHeight();
            }

            // special case, just save RAW ARGB array without any compression
            if (Formats.RAW == this.format && os instanceof ReusableByteArrayOutputStream) {
                final int total = bitmap.getByteCount();
                final ReusableByteArrayOutputStream rbaos = cast(os);
                bitmap.copyPixelsToBuffer(rbaos.asBuffer(total));
                rbaos.setSize(total);
            } else {
                final int q = (int) (100.0 * quality);

                if (!bitmap.compress(compressFormat(this.format, q), q, os)) {
                    throw new RuntimeException("Failed to encode snapshot bitmap");
                }
            }

            return resolution; // return image width and height
        } finally {
            // Recycle the original via CAS handoff: only safe once the UI
            // task is finished. If the UI is still drawing (timeout race),
            // we leave the ref intact and the runnable's finally will
            // recycle when it reaches it. If the runnable already won the
            // race, getAndSet returns null and we skip.
            if (uiTaskFinished.get()) {
                recycleBitmaps(svToRecycle);
                final Bitmap toRecycle = originalToRecycle.getAndSet(null);
                if (toRecycle != null) recycleBitmap(toRecycle);
            }
            // The scaled bitmap (if we created one) is owned exclusively by
            // this thread and never seen by the UI task, so it's always
            // safe to recycle here.
            if (bitmap != originalBitmap) {
                recycleBitmap(bitmap);
            }
        }
    }

    //region Windows above the activity (alerts, dialogs, Modal)
    /** A window above the activity, read on the UI thread. */
    private static final class WindowLayer {
        final View root;
        final int left;
        final int top;
        final int width;
        final int height;
        final float dimAmount;
        final boolean secure;
        @Nullable final Bitmap software;
        final List<MaskInfo> masks;

        WindowLayer(View root, int left, int top, float dimAmount, boolean secure, @Nullable Bitmap software, List<MaskInfo> masks) {
            this.root = root;
            this.left = left;
            this.top = top;
            this.width = root.getWidth();
            this.height = root.getHeight();
            this.dimAmount = dimAmount;
            this.secure = secure;
            this.software = software;
            this.masks = masks;
        }
    }

    /**
     * Alerts and dialogs (a React Native Modal too) open their own window, and the copy above
     * holds only the activity's window. So each window above it is drawn on top, lowest first.
     */
    private void drawWindowsAbove(@NonNull final Bitmap bitmap, @NonNull final View contentView) {
        final List<WindowLayer> layers = new ArrayList<>();
        try {
            runOnUiThreadBlocking(new CancellableUiTask() {
                @Override
                public void run(@NonNull AtomicBoolean cancelled) {
                    final int[] origin = new int[2];
                    contentView.getLocationOnScreen(origin);
                    for (final View root : windowsAbove(contentView.getRootView())) {
                        if (cancelled.get()) return;
                        // One window that cannot be drawn is left out. The other windows are still drawn.
                        try {
                            final WindowLayer layer = readWindow(root, origin);
                            synchronized (layers) {
                                // The caller gave up while this window was read, so nobody draws it.
                                if (cancelled.get()) {
                                    if (layer.software != null) layer.software.recycle();
                                    return;
                                }
                                layers.add(layer);
                            }
                        } catch (final Throwable ex) {
                            Log.w(TAG, "Cannot draw a window above the activity", ex);
                        }
                    }
                }
            }, new AtomicBoolean(false));
        } catch (final Throwable ex) {
            Log.w(TAG, "Cannot read the windows above the activity", ex);
            synchronized (layers) {
                for (final WindowLayer layer : layers) {
                    if (layer.software != null) layer.software.recycle();
                }
                layers.clear();
            }
            return;
        }
        final Canvas canvas = new Canvas(bitmap);
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final Paint black = new Paint();
        black.setColor(Color.BLACK);
        for (final WindowLayer layer : layers) {
            // Pixels first: a dim with no window above it would darken the capture for nothing.
            final Bitmap pixels = layer.secure ? null : layer.software != null ? layer.software : copyWindow(layer.root);
            if (!layer.secure && pixels == null) continue;
            if (layer.dimAmount > 0f) {
                // The system draws this dim between two windows, so no window holds it.
                canvas.drawColor(Color.argb(Math.round(layer.dimAmount * 255), 0, 0, 0));
            }
            if (pixels == null) {
                // A system screenshot shows a FLAG_SECURE window as black, so this does too.
                canvas.drawRect(layer.left, layer.top, layer.left + layer.width, layer.top + layer.height, black);
                continue;
            }
            // A dialog surface is bigger than its view by the same margin on each side, for the shadow.
            canvas.drawBitmap(pixels,
                    layer.left - (pixels.getWidth() - layer.width) / 2f,
                    layer.top - (pixels.getHeight() - layer.height) / 2f,
                    paint);
            pixels.recycle();
            final int count = canvas.save();
            canvas.translate(layer.left, layer.top);
            drawMasks(canvas, layer.masks);
            canvas.restoreToCount(count);
        }
    }

    @NonNull
    private static WindowLayer readWindow(@NonNull final View root, @NonNull final int[] origin) {
        final int[] location = new int[2];
        root.getLocationOnScreen(location);
        final ViewGroup.LayoutParams params = root.getLayoutParams();
        final int flags = params instanceof WindowManager.LayoutParams ? ((WindowManager.LayoutParams) params).flags : 0;
        final float dimAmount = (flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0
                ? ((WindowManager.LayoutParams) params).dimAmount : 0f;
        final boolean secure = (flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
        // Below Android 14, PixelCopy cannot copy a dialog, so it is drawn here.
        final Bitmap software = !secure && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ? drawInSoftware(root) : null;
        final List<MaskInfo> masks = new ArrayList<>();
        collectMaskViews(root, root, masks, new HashSet<View>());
        return new WindowLayer(root, location[0] - origin[0], location[1] - origin[1], dimAmount, secure, software, masks);
    }

    // In a software draw a TextureView stays empty (Skia, video and maps draw into one). So for this
    // one draw, its pixels go into its parent's overlay. A parent draws its overlay right after its
    // children, so this is correct when the TextureView is the top child, as in a Skia canvas.
    @NonNull
    static Bitmap drawInSoftware(@NonNull final View root) {
        final List<TextureView> textures = new ArrayList<>();
        findTextureViews(root, textures);
        final List<ViewGroup> parents = new ArrayList<>();
        final List<BitmapDrawable> patches = new ArrayList<>();
        final List<Boolean> willNotDraw = new ArrayList<>();
        try {
            for (final TextureView texture : textures) {
                final ViewGroup parent = (ViewGroup) texture.getParent();
                final Bitmap pixels = texture.getBitmap();
                if (pixels == null) continue;
                final BitmapDrawable patch = new BitmapDrawable(texture.getResources(), pixels);
                patch.setBounds(texture.getLeft(), texture.getTop(), texture.getRight(), texture.getBottom());
                parent.getOverlay().add(patch);
                parents.add(parent);
                patches.add(patch);
                willNotDraw.add(parent.willNotDraw());
                // A software draw skips draw(), where the overlay is drawn, on a view with nothing of its own to draw.
                parent.setWillNotDraw(false);
            }
            final Bitmap bitmap = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
            try {
                root.draw(new Canvas(bitmap));
                return bitmap;
            } catch (final RuntimeException ex) {
                // A software canvas throws on a hardware bitmap (Glide and Coil can decode to one).
                bitmap.recycle();
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) throw ex;
                return drawWithPicture(root);
            }
        } finally {
            // Last first: when two TextureViews share a parent, the first one saved the parent's real value.
            for (int i = patches.size() - 1; i >= 0; i--) {
                parents.get(i).setWillNotDraw(willNotDraw.get(i));
                parents.get(i).getOverlay().remove(patches.get(i));
                patches.get(i).getBitmap().recycle();
            }
        }
    }

    // A Picture can hold hardware bitmaps, and from API 28 the system can draw one into a bitmap.
    // That bitmap is a hardware bitmap too, so it is copied for the software canvas of the capture.
    @RequiresApi(Build.VERSION_CODES.P)
    @NonNull
    private static Bitmap drawWithPicture(@NonNull final View root) {
        final Picture picture = new Picture();
        try {
            root.draw(picture.beginRecording(root.getWidth(), root.getHeight()));
        } finally {
            picture.endRecording();
        }
        final Bitmap hardware = Bitmap.createBitmap(picture);
        try {
            final Bitmap copy = hardware.copy(Bitmap.Config.ARGB_8888, false);
            if (copy == null) throw new IllegalStateException("Cannot copy the window's hardware bitmap");
            return copy;
        } finally {
            hardware.recycle();
        }
    }

    private static void findTextureViews(@NonNull final View view, @NonNull final List<TextureView> result) {
        if (view.getVisibility() != VISIBLE) return;
        if (view instanceof TextureView) {
            if (((TextureView) view).isAvailable() && view.getParent() instanceof ViewGroup) result.add((TextureView) view);
        } else if (view instanceof ViewGroup) {
            final ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) findTextureViews(group.getChildAt(i), result);
        }
    }

    @Nullable
    private static Bitmap copyWindow(@NonNull final View root) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null;
        final AtomicReference<Bitmap> result = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicInteger status = new AtomicInteger(-1);
        try {
            PixelCopy.request(PixelCopy.Request.Builder.ofWindow(root).build(), Runnable::run, copy -> {
                status.set(copy.getStatus());
                if (copy.getStatus() == PixelCopy.SUCCESS) result.set(copy.getBitmap());
                done.countDown();
            });
            if (!done.await(CAPTURE_SCREEN_PIXEL_COPY_TIMEOUT, TimeUnit.SECONDS)) {
                Log.w(TAG, "Copy of a window above the activity timed out");
            } else if (status.get() != PixelCopy.SUCCESS) {
                Log.w(TAG, "Copy of a window above the activity failed (" + status.get() + ")");
            }
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (final Throwable ex) {
            Log.w(TAG, "Cannot copy a window above the activity", ex);
        }
        return result.get();
    }

    // Android has no public API for the app's windows, so we read WindowManagerGlobal.mViews, as
    // Sentry's session replay does. If that fails, we get none.
    @NonNull
    private static List<View> windowsAbove(@NonNull final View decor) {
        try {
            final Class<?> globalClass = Class.forName("android.view.WindowManagerGlobal");
            final Object global = globalClass.getMethod("getInstance").invoke(null);
            final java.lang.reflect.Field field = globalClass.getDeclaredField("mViews");
            field.setAccessible(true);
            return selectWindowsAbove((List<?>) field.get(global), decor);
        } catch (final Throwable ex) {
            Log.w(TAG, "Cannot list the app's windows", ex);
            return new ArrayList<>();
        }
    }

    /**
     * The visible window roots the activity owns that come after its own, lowest first, as mViews
     * lists them. mViews holds every window of the process, so another activity's windows are in
     * it too (split screen, picture in picture, a translucent activity above this one).
     */
    @NonNull
    static List<View> selectWindowsAbove(@NonNull final List<?> roots, @NonNull final View decor) {
        final List<View> result = new ArrayList<>();
        // A dialog has the activity's token. A popup has the window token of the window it opened
        // from, which can be a dialog. So each window we keep adds its own window token.
        final Set<IBinder> owned = new HashSet<>();
        boolean above = false;
        for (final Object view : roots) {
            if (!(view instanceof View)) continue;
            final View root = (View) view;
            if (view == decor) {
                above = true;
                owned.add(layoutToken(root));
            } else if (!above || !owned.contains(layoutToken(root))) {
                continue;
            } else if (root.isAttachedToWindow() && root.getWindowVisibility() == VISIBLE
                    && root.getWidth() > 0 && root.getHeight() > 0) {
                result.add(root);
            }
            owned.add(root.getWindowToken());
            owned.remove(null);
        }
        return result;
    }

    @Nullable
    private static IBinder layoutToken(@NonNull final View root) {
        final ViewGroup.LayoutParams params = root.getLayoutParams();
        final IBinder token = params instanceof WindowManager.LayoutParams ? ((WindowManager.LayoutParams) params).token : null;
        if (token != null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return token;
        return viewRootToken(root.getParent());
    }

    // Below Android 9, Dialog.show() gives the window manager a copy of the dialog's params, and
    // only the copy gets the token. When the dialog changes an attribute later (a React Native
    // Modal does), its view gets the params without the token. The view root still has it.
    @Nullable
    static IBinder viewRootToken(@Nullable final Object viewRoot) {
        if (viewRoot == null) return null;
        try {
            final java.lang.reflect.Field field = viewRoot.getClass().getDeclaredField("mWindowAttributes");
            field.setAccessible(true);
            final Object params = field.get(viewRoot);
            return params instanceof WindowManager.LayoutParams ? ((WindowManager.LayoutParams) params).token : null;
        } catch (final Throwable ex) {
            return null;
        }
    }
    //endregion

    //region PixelCopy captureScreen path
    /**
     * Window PixelCopy applies to captureScreen (tag == -1) on API 26+ only:
     * the content view is always full-screen and unobscured, so cropping the
     * window to its on-screen rect captures exactly what the old path
     * captured. captureRef keeps the view.draw path because a window crop of
     * a partially covered view would capture the occluding content.
     *
     * <p>Not with handleGLSurfaceViewOnAndroid: a window copy holds only the
     * window's own surface, so SurfaceView content (a separate surface) would
     * be missing. The existing path copies each SurfaceView with PixelCopy instead.
     */
    boolean useWindowPixelCopy() {
        return tag == -1 && !handleGLSurfaceView && isWindowPixelCopySupported();
    }

    /**
     * Package-private (not private) so JVM tests, which run with
     * SDK_INT == 0, can force it via an anonymous subclass.
     */
    boolean isWindowPixelCopySupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O;
    }

    /**
     * Attempt a window-pixel snapshot for captureScreen via
     * {@link PixelCopy#request(Window, Rect, Bitmap, PixelCopy.OnPixelCopyFinishedListener, Handler)}.
     *
     * Unlike the view.draw + child-overlay walk below, a window snapshot
     * holds what the window draws, so TextureView content (e.g. a map) keeps
     * its z-order under the views drawn above it instead of being repainted
     * on top (#492, #150). SurfaceViews are separate surfaces and are not in
     * it, see useWindowPixelCopy().
     *
     * Runs on the capture executor: reads the content rect on the UI thread,
     * posts the request to the main looper and blocks on a latch for the
     * callback. Any failure (no window, no visible rect, PixelCopy error or
     * timeout) recycles the bitmap and returns null, and the caller silently
     * takes the existing view.draw path.
     *
     * Scoped to captureScreen (tag == -1): the content view is always
     * full-screen and unobscured, so cropping the window to its on-screen
     * rect captures exactly what the old path captured. captureRef keeps the
     * existing path because a window crop of a partially covered view would
     * capture the occluding content.
     *
     * @return the window snapshot, owned by the caller, or null on failure.
     */
    @Nullable
    private Bitmap tryPixelCopyCaptureScreen(@NonNull final View contentView, @NonNull final List<MaskInfo> outMasks) {
        final Activity activity = currentActivity;
        if (activity == null) {
            return null;
        }
        final Window window;
        try {
            window = activity.getWindow();
        } catch (final Throwable ex) {
            Log.w(TAG, "PixelCopy captureScreen: no window, falling back to view.draw", ex);
            return null;
        }
        if (window == null) {
            return null;
        }
        // Read geometry on the UI thread: layout may be mid-flight and
        // getLocationInWindow must run where the view lives.
        final AtomicReference<Rect> rectRef = new AtomicReference<>();
        final AtomicBoolean uiTaskFinished = new AtomicBoolean(false);
        final Rect srcRect;
        try {
            runOnUiThreadBlocking(new CancellableUiTask() {
                @Override
                public void run(@NonNull AtomicBoolean cancelled) {
                    if (cancelled.get()) return;
                    collectMaskViews(contentView, contentView, outMasks, new HashSet<View>());
                    final int[] location = new int[2];
                    contentView.getLocationInWindow(location);
                    rectRef.set(new Rect(
                            location[0],
                            location[1],
                            location[0] + contentView.getWidth(),
                            location[1] + contentView.getHeight()));
                }
            }, uiTaskFinished);
            srcRect = rectRef.get();
            if (srcRect == null || srcRect.isEmpty()) {
                outMasks.clear();
                return null;
            }
        } catch (final Throwable ex) {
            outMasks.clear();
            Log.w(TAG, "PixelCopy captureScreen: no content rect, falling back to view.draw", ex);
            return null;
        }
        // Crops the window to the content view's on-screen rect, so the
        // snapshot covers exactly what captureScreen captured before
        // (android.R.id.content, i.e. below the status bar) at the same size.
        final Bitmap buffer;
        try {
            buffer = getBitmapForScreenshot(srcRect.width(), srcRect.height());
        } catch (final Throwable ex) {
            outMasks.clear();
            Log.w(TAG, "PixelCopy captureScreen: no bitmap, falling back to view.draw", ex);
            return null;
        }
        // Same late-callback discipline as captureSurfaceView (#681): once
        // abandoned after a timeout, the callback recycles instead of handing
        // over a bitmap the caller may already have recycled.
        final AtomicReference<Bitmap> pending = new AtomicReference<>(buffer);
        final AtomicBoolean abandoned = new AtomicBoolean(false);
        final AtomicInteger copyResult = new AtomicInteger(-1);
        final CountDownLatch completed = new CountDownLatch(1);
        try {
            PixelCopy.request(window, srcRect, buffer,
                    new PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int result) {
                            copyResult.set(result);
                            completed.countDown();
                            if (abandoned.get()) {
                                final Bitmap unused = pending.getAndSet(null);
                                if (unused != null) recycleBitmap(unused);
                            }
                        }
                    }, new Handler(Looper.getMainLooper()));
        } catch (final Throwable ex) {
            // IllegalArgumentException (bad window/rect/bitmap) or anything
            // the platform throws synchronously: not ours to retry.
            outMasks.clear();
            recycleBitmap(buffer);
            Log.w(TAG, "PixelCopy captureScreen: request failed, falling back to view.draw", ex);
            return null;
        }
        try {
            if (completed.await(CAPTURE_SCREEN_PIXEL_COPY_TIMEOUT, TimeUnit.SECONDS)
                    && copyResult.get() == PixelCopy.SUCCESS) {
                return pending.getAndSet(null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "PixelCopy captureScreen: interrupted, falling back to view.draw", e);
        } finally {
            abandoned.set(true);
            // Covers completion immediately before abandonment. The callback
            // covers completion after it; getAndSet gives exactly one owner.
            if (completed.getCount() == 0) {
                final Bitmap unused = pending.getAndSet(null);
                if (unused != null) recycleBitmap(unused);
            }
        }
        outMasks.clear();
        Log.w(TAG, "PixelCopy captureScreen: copy "
                + (completed.getCount() == 0 ? "failed (" + copyResult.get() + ")" : "timed out")
                + ", falling back to view.draw");
        return null;
    }

    /**
     * Scale (per the width/height options), encode and return the resolution
     * of a PixelCopy window snapshot, sharing the same tail as the view.draw
     * path in captureViewImpl. The bitmap is exclusively owned by the capture
     * executor here, so unlike the draw path no UI-thread handoff applies:
     * this method recycles both the original and the scaled bitmap (when
     * created), the same pair the draw path's finally handles.
     */
    private Point encodeWindowBitmap(@NonNull Bitmap bitmap, @NonNull final OutputStream os) {
        final Bitmap original = bitmap;
        final Point resolution = new Point(bitmap.getWidth(), bitmap.getHeight());
        try {
            if (width != null && height != null && (width != resolution.x || height != resolution.y)) {
                bitmap = Bitmap.createScaledBitmap(bitmap, width, height, true);
                resolution.x = bitmap.getWidth();
                resolution.y = bitmap.getHeight();
            }

            // special case, just save RAW ARGB array without any compression
            if (Formats.RAW == this.format && os instanceof ReusableByteArrayOutputStream) {
                final int total = bitmap.getByteCount();
                final ReusableByteArrayOutputStream rbaos = cast(os);
                bitmap.copyPixelsToBuffer(rbaos.asBuffer(total));
                rbaos.setSize(total);
            } else {
                final int q = (int) (100.0 * quality);

                if (!bitmap.compress(compressFormat(this.format, q), q, os)) {
                    throw new RuntimeException("Failed to encode snapshot bitmap");
                }
            }

            return resolution; // return image width and height
        } finally {
            recycleBitmap(original);
            if (bitmap != original) {
                recycleBitmap(bitmap);
            }
        }
    }
    //endregion

    @Nullable
    private Bitmap captureSurfaceView(@NonNull final SurfaceView view) {
        if (view.getWidth() <= 0 || view.getHeight() <= 0) return null;

        final Bitmap buffer = getExactBitmapForScreenshot(view.getWidth(), view.getHeight());
        final AtomicReference<Bitmap> pending = new AtomicReference<>(buffer);
        final AtomicBoolean abandoned = new AtomicBoolean(false);
        final AtomicInteger result = new AtomicInteger(-1);
        final CountDownLatch completed = new CountDownLatch(1);
        try {
            PixelCopy.request(view, buffer, new PixelCopy.OnPixelCopyFinishedListener() {
                @Override
                public void onPixelCopyFinished(int copyResult) {
                    result.set(copyResult);
                    completed.countDown();
                    // A timed-out capture must leave this buffer alone until
                    // PixelCopy finishes writing. Never touch its parent canvas
                    // here: that capture may already have returned to the pool.
                    if (abandoned.get()) {
                        final Bitmap unused = pending.getAndSet(null);
                        if (unused != null) recycleBitmap(unused);
                    }
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (IllegalArgumentException e) {
            recycleBitmap(buffer);
            Log.e(TAG, "Cannot PixelCopy for " + view, e);
            return null;
        }

        try {
            if (completed.await(SURFACE_VIEW_READ_PIXELS_TIMEOUT, TimeUnit.SECONDS)
                    && result.get() == PixelCopy.SUCCESS) {
                return pending.getAndSet(null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.e(TAG, "Interrupted PixelCopy for " + view, e);
        } finally {
            abandoned.set(true);
            // Covers completion immediately before abandonment. The callback
            // covers completion after it; getAndSet gives exactly one owner.
            if (completed.getCount() == 0) {
                final Bitmap unused = pending.getAndSet(null);
                if (unused != null) recycleBitmap(unused);
            }
        }
        return null;
    }

    /**
     * Walk the parent chain from {@code child} up to (but not including)
     * {@code root}, returning the visited views in leaf-to-root order.
     * Guards against three failure modes that surfaced in #488:
     * <ul>
     *   <li>{@code child == root}: the captured view is itself a
     *       non-ViewGroup (e.g. a SurfaceView captured directly with
     *       {@code handleGLSurfaceView=true}), so {@code getAllChildren}
     *       returns {@code [v]} and we have no ancestors to walk.</li>
     *   <li>Null parent encountered mid-walk: the child wasn't (or no
     *       longer is) a descendant of root.</li>
     *   <li>Non-View {@link android.view.ViewParent} encountered (e.g.
     *       {@code ViewRootImpl} when walking past root): casting it to
     *       {@code View} would throw {@code ClassCastException}.</li>
     * </ul>
     * The original {@code do/while} loop blindly cast and dereferenced
     * {@code iterator.getParent()} and crashed in any of those cases.
     */
    @NonNull
    static List<View> walkAncestors(@NonNull final View child, @NonNull final View root) {
        final List<View> ms = new ArrayList<>();
        if (child == root) {
            return ms;
        }
        View iterator = child;
        while (iterator != null && iterator != root) {
            ms.add(iterator);
            final android.view.ViewParent parent = iterator.getParent();
            iterator = (parent instanceof View) ? (View) parent : null;
        }
        return ms;
    }

    //region Z-ordered TextureView / SurfaceView overlay compositing
    @NonNull
    static List<View> getChildrenInDrawingOrder(@NonNull final ViewGroup group) {
        final int count = group.getChildCount();
        final List<View> ordered = new ArrayList<>(count);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            final boolean[] seen = new boolean[count];
            for (int i = 0; i < count; i++) {
                final int idx;
                try {
                    idx = group.getChildDrawingOrder(i);
                } catch (RuntimeException ex) {
                    ordered.clear();
                    break;
                }
                if (idx < 0 || idx >= count || seen[idx]) {
                    ordered.clear();
                    break;
                }
                seen[idx] = true;
                final View child = group.getChildAt(idx);
                if (child != null) ordered.add(child);
            }
        }
        if (ordered.isEmpty() && count > 0) {
            for (int i = 0; i < count; i++) {
                final View child = group.getChildAt(i);
                if (child != null) ordered.add(child);
            }
        }
        Collections.sort(ordered, (a, b) -> Float.compare(a.getZ(), b.getZ()));
        return ordered;
    }

    /**
     * Collect visible, non-empty {@link TextureView}s (and {@link SurfaceView}s
     * when {@code includeSurfaceViews} is true) inside {@code root} in drawing
     * order. {@code root}'s own alpha is ignored (matching {@link View#draw(Canvas)}
     * so {@code opacity: 0} share cards still capture), while hidden or
     * zero-alpha descendant subtrees are skipped.
     */
    @NonNull
    static List<View> collectVisibleDeferredViews(
            @NonNull final View root,
            final boolean includeSurfaceViews) {
        return collectVisibleDeferredViews(root, includeSurfaceViews, Collections.<View>emptySet());
    }

    @NonNull
    static List<View> collectVisibleDeferredViews(
            @NonNull final View root,
            final boolean includeSurfaceViews,
            @NonNull final Set<View> maskedNodes) {
        final View captureRoot = root.getRootView();
        if (!hasDeferredViews(root, true, captureRoot, includeSurfaceViews, maskedNodes)) {
            return Collections.emptyList();
        }
        final List<View> result = new ArrayList<>();
        collectVisibleDeferredViewsImpl(root, true, captureRoot, includeSurfaceViews, maskedNodes, result);
        return result;
    }

    private static boolean hasDeferredViews(
            @NonNull final View v,
            final boolean isRoot,
            @Nullable final View captureRoot,
            final boolean includeSurfaceViews,
            @NonNull final Set<View> maskedNodes) {
        // A React Native Modal returns its dialog's views as its own children. They are in
        // another window, which drawWindowsAbove draws, so skip them here.
        if (v.getRootView() != captureRoot) return false;
        if (maskedNodes.contains(v)) return false;
        if (!isRoot && (v.getVisibility() != VISIBLE || v.getAlpha() <= 0f)) return false;
        if (v instanceof TextureView || (includeSurfaceViews && v instanceof SurfaceView)) {
            return v.getVisibility() == VISIBLE && v.getWidth() > 0 && v.getHeight() > 0;
        }
        if (v instanceof ViewGroup) {
            final ViewGroup g = (ViewGroup) v;
            for (int i = 0, n = g.getChildCount(); i < n; i++) {
                final View child = g.getChildAt(i);
                if (child != null && hasDeferredViews(child, false, captureRoot, includeSurfaceViews, maskedNodes)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void collectVisibleDeferredViewsImpl(
            @NonNull final View v,
            final boolean isRoot,
            @Nullable final View captureRoot,
            final boolean includeSurfaceViews,
            @NonNull final Set<View> maskedNodes,
            @NonNull final List<View> result) {
        if (v.getRootView() != captureRoot) return;
        if (maskedNodes.contains(v)) return;
        if (!isRoot && (v.getVisibility() != VISIBLE || v.getAlpha() <= 0f)) return;
        if (v instanceof TextureView || (includeSurfaceViews && v instanceof SurfaceView)) {
            if (v.getVisibility() == VISIBLE && v.getWidth() > 0 && v.getHeight() > 0) {
                result.add(v);
            }
            return;
        }
        if (v instanceof ViewGroup) {
            for (final View child : getChildrenInDrawingOrder((ViewGroup) v)) {
                collectVisibleDeferredViewsImpl(child, false, captureRoot, includeSurfaceViews, maskedNodes, result);
            }
        }
    }

    @NonNull
    static List<View> collectOverlaysAbove(@NonNull final View root, @NonNull final View target) {
        final List<View> overlays = new ArrayList<>();
        final View captureRoot = root.getRootView();
        View current = target;
        while (current != null && current != root) {
            final ViewParent parent = current.getParent();
            if (!(parent instanceof ViewGroup)) break;
            final List<View> ordered = getChildrenInDrawingOrder((ViewGroup) parent);
            final int idx = ordered.indexOf(current);
            if (idx >= 0) {
                for (int i = idx + 1; i < ordered.size(); i++) {
                    final View sibling = ordered.get(i);
                    if (sibling.getRootView() != captureRoot) continue;
                    if (sibling.getVisibility() == VISIBLE && sibling.getAlpha() > 0f) {
                        overlays.add(sibling);
                    }
                }
            }
            current = (ViewGroup) parent;
        }
        return overlays;
    }

    private static float applyRelativeTransformsAndClips(
            @NonNull final Canvas c,
            @NonNull final View root,
            @NonNull final View target,
            final boolean isBitmapTarget) {
        final List<View> ancestors = walkAncestors(target, root);
        float effectiveAlpha = 1f;
        if (root instanceof ViewGroup) {
            clipPaddingIfNeeded(c, (ViewGroup) root);
        }
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            final View v = ancestors.get(i);
            effectiveAlpha *= v.getAlpha();
            final float sx = v.getScaleX();
            final float sy = v.getScaleY();
            if (effectiveAlpha <= 0f || sx == 0f || sy == 0f) return 0f;

            c.translate(v.getLeft() + v.getTranslationX(), v.getTop() + v.getTranslationY());
            if (v.getRotation() != 0f) {
                c.rotate(v.getRotation(), v.getPivotX(), v.getPivotY());
            }
            if (sx != 1f || sy != 1f) {
                c.scale(sx, sy, v.getPivotX(), v.getPivotY());
            }
            final Rect clipBounds = v.getClipBounds();
            if (clipBounds != null) {
                c.clipRect(clipBounds);
            }
            final boolean isTarget = (i == 0);
            if (isTarget && isBitmapTarget) {
                if (v.getWidth() > 0 && v.getHeight() > 0) {
                    c.clipRect(0, 0, v.getWidth(), v.getHeight());
                }
                continue;
            }
            final ViewParent vp = v.getParent();
            if (((vp instanceof ViewGroup && ((ViewGroup) vp).getClipChildren())
                    || (!isTarget && v instanceof ViewGroup && clipsDescendants((ViewGroup) v)))
                    && v.getWidth() > 0 && v.getHeight() > 0) {
                c.clipRect(0, 0, v.getWidth(), v.getHeight());
            }
            if (!isTarget && v instanceof ViewGroup) {
                clipPaddingIfNeeded(c, (ViewGroup) v);
            }
            if (v.getScrollX() != 0 || v.getScrollY() != 0) {
                c.translate(-v.getScrollX(), -v.getScrollY());
            }
        }
        return effectiveAlpha;
    }

    private static boolean clipsDescendants(@NonNull final ViewGroup vg) {
        if (vg.getClipChildren()) return true;
        if (vg instanceof ReactOverflowView) {
            final String overflow = ((ReactOverflowView) vg).getOverflow();
            return overflow != null && !"visible".equals(overflow);
        }
        return false;
    }

    private static void clipPaddingIfNeeded(@NonNull final Canvas c, @NonNull final ViewGroup vg) {
        if (!vg.getClipToPadding()) return;
        final int pl = vg.getPaddingLeft();
        final int pt = vg.getPaddingTop();
        final int pr = vg.getPaddingRight();
        final int pb = vg.getPaddingBottom();
        if ((pl | pt | pr | pb) != 0 && vg.getWidth() > 0 && vg.getHeight() > 0) {
            c.clipRect(pl, pt, vg.getWidth() - pr, vg.getHeight() - pb);
        }
    }

    /**
     * Capture visible {@link SurfaceView}s on the background executor thread
     * (PixelCopy delivers callbacks on the main looper, so awaiting it on the
     * UI thread would deadlock).
     */
    @NonNull
    private Map<SurfaceView, Bitmap> captureSurfaceViews(@NonNull final View root) {
        final AtomicReference<List<View>> svRef = new AtomicReference<>();
        runOnUiThreadBlocking(cancelled -> {
            if (!cancelled.get()) {
                final Set<View> maskedNodes = new HashSet<>();
                collectMaskViews(root, root, new ArrayList<MaskInfo>(), maskedNodes);
                svRef.set(collectVisibleDeferredViews(root, true, maskedNodes));
            }
        }, new AtomicBoolean(false));
        final List<View> views = svRef.get();
        if (views == null || views.isEmpty()) return Collections.emptyMap();

        final Map<SurfaceView, Bitmap> captured = new IdentityHashMap<>();
        boolean ok = false;
        try {
            for (final View v : views) {
                if (v instanceof SurfaceView) {
                    final Bitmap bmp = captureSurfaceView((SurfaceView) v);
                    if (bmp != null) captured.put((SurfaceView) v, bmp);
                }
            }
            ok = true;
            return captured;
        } finally {
            if (!ok) {
                for (final Bitmap b : captured.values()) recycleBitmap(b);
            }
        }
    }

    private static void recycleBitmaps(@NonNull final AtomicReference<Collection<Bitmap>> ref) {
        final Collection<Bitmap> bitmaps = ref.getAndSet(null);
        if (bitmaps != null) {
            for (final Bitmap b : bitmaps) recycleBitmap(b);
        }
    }

    private static void compositeDeferredViews(
            @NonNull final Canvas c,
            @NonNull final View root,
            @NonNull final Paint basePaint,
            @NonNull final Map<SurfaceView, Bitmap> surfaceBitmaps,
            @NonNull final Set<View> maskedNodes) {
        final List<View> targets = collectVisibleDeferredViews(root, !surfaceBitmaps.isEmpty(), maskedNodes);
        if (targets.isEmpty()) return;

        Matrix identity = null;
        for (final View target : targets) {
            if (target instanceof TextureView) {
                final TextureView tv = (TextureView) target;
                final boolean wasOpaque = tv.isOpaque();
                final Bitmap buffer = getExactBitmapForScreenshot(tv.getWidth(), tv.getHeight());
                try {
                    tv.setOpaque(false); // switch off background fill only for this copy
                    tv.getBitmap(buffer);
                    if (identity == null) identity = new Matrix();
                    compositeBitmapWithOverlays(c, identity, root, tv, buffer, basePaint);
                } finally {
                    tv.setOpaque(wasOpaque);
                    recycleBitmap(buffer);
                }
            } else if (target instanceof SurfaceView) {
                final Bitmap svBitmap = surfaceBitmaps.get(target);
                if (svBitmap != null) {
                    if (identity == null) identity = new Matrix();
                    compositeBitmapWithOverlays(c, identity, root, target, svBitmap, basePaint);
                }
            }
        }
    }

    private static void compositeBitmapWithOverlays(
            @NonNull final Canvas c,
            @NonNull final Matrix identityMatrix,
            @NonNull final View root,
            @NonNull final View target,
            @NonNull final Bitmap targetBitmap,
            @NonNull final Paint basePaint) {
        final int clipSave = c.save();
        try {
            final float targetAlpha = applyRelativeTransformsAndClips(c, root, target, true);
            if (targetAlpha <= 0f) return;

            final Paint paint;
            if (targetAlpha < 1f) {
                paint = new Paint(basePaint);
                paint.setAlpha(Math.round(targetAlpha * 255f));
            } else {
                paint = basePaint;
            }
            c.drawBitmap(targetBitmap, 0, 0, paint);

            // Re-draw sibling subtrees painted after target while keeping the
            // canvas clipped to target's region so semi-transparent overlays
            // outside target are not double-blended.
            final List<View> overlays = collectOverlaysAbove(root, target);
            if (!overlays.isEmpty()) {
                //noinspection deprecation — fresh software Canvas(Bitmap); keeps device-space clip
                c.setMatrix(identityMatrix);
                for (final View overlay : overlays) {
                    final int overlaySave = c.save();
                    try {
                        final float alpha = applyRelativeTransformsAndClips(c, root, overlay, false);
                        if (alpha <= 0f) continue;
                        if (alpha < 1f) {
                            c.saveLayerAlpha(null, Math.round(alpha * 255f));
                        }
                        overlay.draw(c);
                    } finally {
                        c.restoreToCount(overlaySave);
                    }
                }
            }
        } finally {
            c.restoreToCount(clipSave);
        }
    }
    //endregion

    public static final String MASK_TAG_PREFIX = "rn-view-shot-mask:";

    static class MaskInfo {
        final int color;
        final Matrix matrix;
        final int width;
        final int height;
        @Nullable final RectF clipRect;

        MaskInfo(final int color, @NonNull final Matrix matrix, final int width, final int height, @Nullable final RectF clipRect) {
            this.color = color;
            this.matrix = matrix;
            this.width = width;
            this.height = height;
            this.clipRect = clipRect;
        }
    }

    static int parseMaskColor(@NonNull final String tag) {
        try {
            final String hex = tag.substring(MASK_TAG_PREFIX.length()).trim();
            return (int) Long.parseLong(hex, 16);
        } catch (final Throwable t) {
            return Color.BLACK;
        }
    }

    /**
     * Matrix mapping {@code child}'s coordinates to the canvas {@code root} is
     * drawn on. Same composition as {@code View.draw(canvas, parent, time)}:
     * each view, from root to child, pre-concats its offset then its matrix.
     */
    @NonNull
    static Matrix computeRelativeTransform(@NonNull final View child, @NonNull final View root) {
        final Matrix totalMatrix = new Matrix();
        final List<View> ancestors = walkAncestors(child, root);
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            final View v = ancestors.get(i);
            // root.draw(canvas) doesn't apply root's own scroll: that is done by
            // its parent when it draws it.
            final View parent = getParentView(v);
            final boolean scrolls = parent != null && parent != root;
            final int scrollX = scrolls ? parent.getScrollX() : 0;
            final int scrollY = scrolls ? parent.getScrollY() : 0;
            totalMatrix.preTranslate(v.getLeft() - scrollX, v.getTop() - scrollY);
            if (!v.getMatrix().isIdentity()) {
                totalMatrix.preConcat(v.getMatrix());
            }
        }
        return totalMatrix;
    }

    @Nullable
    private static View getParentView(@NonNull final View v) {
        final ViewParent parent = v.getParent();
        return (parent instanceof View) ? (View) parent : null;
    }

    /**
     * Whether what {@code view} contains is clipped to its bounds, either:
     * <ul>
     *   <li>by itself: React Native views disable clipChildren and implement
     *       `overflow` when drawing their children, or</li>
     *   <li>by its parent: clipChildren clips each child to the child's own
     *       bounds (not to the bounds of the view it is set on).</li>
     * </ul>
     * Must not return true for a view that doesn't clip: the mask would be
     * clipped while the content it hides is not.
     */
    private static boolean clipsToBounds(@NonNull final View view) {
        if (view instanceof ReactOverflowView) {
            final String overflow = ((ReactOverflowView) view).getOverflow();
            if (ViewProps.HIDDEN.equals(overflow) || ViewProps.SCROLL.equals(overflow)) {
                return true;
            }
        }
        final View parent = getParentView(view);
        return parent instanceof ViewGroup && ((ViewGroup) parent).getClipChildren();
    }

    @Nullable
    static RectF computeAncestorClipRect(@NonNull final View child, @NonNull final View root) {
        RectF clipRect = null;
        if (root.getWidth() > 0 && root.getHeight() > 0) {
            clipRect = new RectF(0, 0, root.getWidth(), root.getHeight());
        }
        for (final View ancestor : walkAncestors(child, root)) {
            if (ancestor == child || !clipsToBounds(ancestor)) continue;
            if (ancestor.getWidth() > 0 && ancestor.getHeight() > 0) {
                final RectF ancestorBounds = new RectF(0, 0, ancestor.getWidth(), ancestor.getHeight());
                computeRelativeTransform(ancestor, root).mapRect(ancestorBounds);
                if (clipRect == null) {
                    clipRect = ancestorBounds;
                } else if (!clipRect.intersect(ancestorBounds)) {
                    clipRect.setEmpty();
                    return clipRect;
                }
            }
        }
        return clipRect;
    }

    static void collectMaskViews(
            @NonNull final View v,
            @NonNull final View root,
            @NonNull final List<MaskInfo> masks,
            @NonNull final Set<View> maskedViewNodes) {
        if (v.getVisibility() != VISIBLE || v.getAlpha() < 0.01f) {
            return;
        }
        final Object tag = v.getTag(com.facebook.react.R.id.view_tag_native_id);
        if (tag instanceof String && ((String) tag).startsWith(MASK_TAG_PREFIX)) {
            // A React Native Modal returns its dialog's views as its own children. A mask in the
            // dialog gets its rect with the dialog (see drawWindowsAbove). It still goes in
            // maskedViewNodes, so nothing under it is drawn here.
            if (v.getWidth() > 0 && v.getHeight() > 0 && v.getRootView() == root.getRootView()) {
                final int color = parseMaskColor((String) tag);
                final Matrix matrix = computeRelativeTransform(v, root);
                final RectF clipRect = computeAncestorClipRect(v, root);
                masks.add(new MaskInfo(color, matrix, v.getWidth(), v.getHeight(), clipRect));
            }
            maskedViewNodes.add(v);
            return; // Prune recursion: nested children are covered by this mask
        }
        if (v instanceof ViewGroup) {
            final ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectMaskViews(group.getChildAt(i), root, masks, maskedViewNodes);
            }
        }
    }

    static boolean isDescendantOfAny(@NonNull final View child, @NonNull final Set<View> maskedNodes) {
        if (maskedNodes.isEmpty()) {
            return false;
        }
        ViewParent parent = child.getParent();
        while (parent instanceof View) {
            if (maskedNodes.contains(parent)) {
                return true;
            }
            parent = parent.getParent();
        }
        return false;
    }

    static void drawMasks(@NonNull final Canvas c, @NonNull final List<MaskInfo> masks) {
        if (masks.isEmpty()) return;
        final Paint paint = new Paint();
        paint.setStyle(Paint.Style.FILL);
        for (final MaskInfo mask : masks) {
            if (mask.clipRect != null && mask.clipRect.isEmpty()) {
                continue;
            }
            final int count = c.save();
            try {
                if (mask.clipRect != null) {
                    c.clipRect(mask.clipRect);
                }
                c.concat(mask.matrix);
                paint.setColor(mask.color);
                c.drawRect(0, 0, mask.width, mask.height, paint);
            } finally {
                c.restoreToCount(count);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends A, A> T cast(final A instance) {
        return (T) instance;
    }
    //endregion

    //region Cache re-usable bitmaps
    /**
     * Synchronization guard.
     */
    private static final Object guardBitmaps = new Object();
    /**
     * Reusable bitmaps for screenshots.
     */
    private static final Set<Bitmap> weakBitmaps = Collections.newSetFromMap(new WeakHashMap<Bitmap, Boolean>());

    /**
     * Propose allocation size of the array output stream.
     */
    static int proposeSize(@NonNull final View view) {
        final int w = view.getWidth();
        final int h = view.getHeight();

        return Math.min(w * h * ARGB_SIZE, 32);
    }

    /**
     * Return bitmap to set of available.
     */
    private static void recycleBitmap(@NonNull final Bitmap bitmap) {
        synchronized (guardBitmaps) {
            weakBitmaps.add(bitmap);
        }
    }

    /**
     * Empty the reusable set. For tests that mock {@link Bitmap}: the set is
     * static, so without this a mock recycled by one test can be handed to the
     * next one, depending on when the GC clears it.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    static void clearBitmapPool() {
        synchronized (guardBitmaps) {
            weakBitmaps.clear();
        }
    }

    /**
     * Try to find a bitmap for screenshot in reusable set and if not found create a new one.
     */
    @NonNull
    private static Bitmap getBitmapForScreenshot(final int width, final int height) {
        synchronized (guardBitmaps) {
            for (final Bitmap bmp : weakBitmaps) {
                if (bmp.getWidth() == width && bmp.getHeight() == height) {
                    weakBitmaps.remove(bmp);
                    bmp.eraseColor(Color.TRANSPARENT);
                    return bmp;
                }
            }
        }

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }

    /**
     * Try to find a bitmap with exact width and height for screenshot in reusable set and if
     * not found create a new one.
     */
    @NonNull
    private static Bitmap getExactBitmapForScreenshot(final int width, final int height) {
        synchronized (guardBitmaps) {
            for (final Bitmap bmp : weakBitmaps) {
                if (bmp.getWidth() == width && bmp.getHeight() == height) {
                    weakBitmaps.remove(bmp);
                    bmp.eraseColor(Color.TRANSPARENT);
                    return bmp;
                }
            }
        }

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }
    //endregion

    //region Nested declarations

    /**
     * Stream that can re-use pre-allocated buffer.
     */
    @SuppressWarnings("WeakerAccess")
    public static class ReusableByteArrayOutputStream extends ByteArrayOutputStream {
        private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;

        public ReusableByteArrayOutputStream(@NonNull final byte[] buffer) {
            super(0);

            this.buf = buffer;
        }

        /**
         * Get access to inner buffer without any memory copy operations.
         */
        public byte[] innerBuffer() {
            return this.buf;
        }

        @NonNull
        public ByteBuffer asBuffer(final int size) {
            if (this.buf.length < size) {
                grow(size);
            }

            return ByteBuffer.wrap(this.buf);
        }

        public void setSize(final int size) {
            this.count = size;
        }

        /**
         * Increases the capacity to ensure that it can hold at least the
         * number of elements specified by the minimum capacity argument.
         *
         * @param minCapacity the desired minimum capacity
         */
        protected void grow(int minCapacity) {
            // overflow-conscious code
            int oldCapacity = buf.length;
            int newCapacity = oldCapacity << 1;
            if (newCapacity - minCapacity < 0)
                newCapacity = minCapacity;
            if (newCapacity - MAX_ARRAY_SIZE > 0)
                newCapacity = hugeCapacity(minCapacity);
            buf = Arrays.copyOf(buf, newCapacity);
        }

        protected static int hugeCapacity(int minCapacity) {
            if (minCapacity < 0) // overflow
                throw new OutOfMemoryError();

            return (minCapacity > MAX_ARRAY_SIZE) ?
                    Integer.MAX_VALUE :
                    MAX_ARRAY_SIZE;
        }

    }
    //endregion

}
