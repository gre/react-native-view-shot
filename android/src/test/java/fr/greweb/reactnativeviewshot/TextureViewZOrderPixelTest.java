package fr.greweb.reactnativeviewshot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.util.Base64;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.uimanager.ReactOverflowView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.List;

/**
 * Robolectric pixel tests (real Android {@link View}s, {@link android.graphics.Matrix}es,
 * and native Skia {@link android.graphics.Canvas}) for z-ordered {@link TextureView}
 * compositing in {@link ViewShot}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextureViewZOrderPixelTest {

    private Context context;

    private static class FakeTextureView extends TextureView {
        private final int color;

        FakeTextureView(Context context, int color) {
            super(context);
            this.color = color;
        }

        @Override
        public Bitmap getBitmap(Bitmap bitmap) {
            bitmap.eraseColor(color);
            return bitmap;
        }
    }

    /** Like ReactViewGroup: clipChildren is off and {@code overflow} decides clipping. */
    private static class OverflowView extends FrameLayout implements ReactOverflowView {
        private final String overflow;

        OverflowView(Context context, String overflow) {
            super(context);
            this.overflow = overflow;
            setClipChildren(false);
        }

        @Override
        public String getOverflow() {
            return overflow;
        }
    }

    @Before
    public void setUp() {
        ViewShot.clearBitmapPool();
        context = RuntimeEnvironment.getApplication();
    }

    private static <T extends View> T add(ViewGroup parent, T view, int x, int y, int w, int h) {
        parent.addView(view);
        view.layout(x, y, x + w, y + h);
        return view;
    }

    private Bitmap captureRefBitmap(View root) {
        final Promise promise = mock(Promise.class);
        final ViewShot shot = new ViewShot(
                7, "png", ViewShot.Formats.PNG, 1.0, null, null, null,
                ViewShot.Results.BASE_64, false,
                mock(ReactApplicationContext.class), null, false, promise, Runnable::run);
        shot.execute(tag -> root);

        verify(promise, never()).reject(anyString(), anyString());
        verify(promise, never()).reject(anyString(), anyString(), any(Throwable.class));
        final ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(promise).resolve(captor.capture());

        final byte[] png = Base64.decode((String) captor.getValue(), Base64.DEFAULT);
        final Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
        assertNotNull("decoded capture bitmap", bmp);
        return bmp;
    }

    @Test
    public void overflowingTextureViewInNativeClipChildrenContainerIsNotOverClipped() {
        final FrameLayout root = new FrameLayout(context);
        root.setClipChildren(false);
        root.layout(0, 0, 200, 200);

        // Native FrameLayout has clipChildren=true by default; clipChildren clips
        // each child to the child's own bounds, NOT to the container's bounds.
        final FrameLayout container = add(root, new FrameLayout(context), 0, 0, 100, 100);
        assertTrue(container.getClipChildren());
        add(container, new FakeTextureView(context, Color.GREEN), 0, 0, 160, 100);

        final Bitmap captured = captureRefBitmap(root);
        assertEquals(Color.GREEN, captured.getPixel(50, 50));
        assertEquals("overflowing region should not be over-clipped", Color.GREEN, captured.getPixel(130, 50));
    }

    @Test
    public void overflowHiddenReactContainerClipsTextureView() {
        final FrameLayout root = new FrameLayout(context);
        root.setClipChildren(false);
        root.layout(0, 0, 200, 200);

        final OverflowView container = add(root, new OverflowView(context, "hidden"), 0, 0, 100, 100);
        add(container, new FakeTextureView(context, Color.GREEN), 0, 0, 160, 100);

        final Bitmap captured = captureRefBitmap(root);
        assertEquals(Color.GREEN, captured.getPixel(50, 50));
        assertNotEquals("overflow:hidden must clip overflowing region", Color.GREEN, captured.getPixel(130, 50));
    }

    @Test
    public void rotationYOnParentPreserves3DTransformForTextureViewAndOverlay() {
        final FrameLayout root = new FrameLayout(context);
        root.setClipChildren(false);
        root.layout(0, 0, 200, 200);

        final FrameLayout parent = add(root, new FrameLayout(context), 0, 0, 200, 200);
        parent.setClipChildren(false);
        parent.setPivotX(100f);
        parent.setPivotY(100f);
        parent.setRotationY(60f);

        add(parent, new FakeTextureView(context, Color.GREEN), 20, 40, 160, 120);
        final View overlay = add(parent, new View(context), 80, 80, 40, 40);
        overlay.setBackgroundColor(Color.RED);

        final Bitmap captured = captureRefBitmap(root);
        // With rotationY(60°) around x=100, cos(60°)=0.5 foreshortens the [20..180]
        // TextureView inward to ~[60..140]; if 3D transforms were dropped, (25, 100)
        // and (175, 100) would still be GREEN.
        assertNotEquals("left edge should be foreshortened by rotationY", Color.GREEN, captured.getPixel(25, 100));
        assertNotEquals("right edge should be foreshortened by rotationY", Color.GREEN, captured.getPixel(175, 100));
        assertEquals("TextureView visible inside foreshortened bounds", Color.GREEN, captured.getPixel(70, 100));
        assertEquals("overlay preserved above TextureView", Color.RED, captured.getPixel(100, 100));
    }

    @Test
    public void overlayStaysAboveTextureViewAndBackgroundStaysBehind() {
        final FrameLayout root = new FrameLayout(context);
        root.setClipChildren(false);
        root.layout(0, 0, 200, 200);

        final View behind = add(root, new View(context), 0, 0, 200, 200);
        behind.setBackgroundColor(Color.BLUE);

        add(root, new FakeTextureView(context, Color.GREEN), 20, 20, 160, 160);

        final View overlay = add(root, new View(context), 60, 60, 80, 80);
        overlay.setBackgroundColor(Color.RED);

        final Bitmap captured = captureRefBitmap(root);
        assertEquals("background visible outside TextureView", Color.BLUE, captured.getPixel(10, 10));
        assertEquals("TextureView covers background", Color.GREEN, captured.getPixel(30, 30));
        assertEquals("overlay stays above TextureView", Color.RED, captured.getPixel(100, 100));
    }

    @Test
    public void modalDialogViewsInAnotherWindowAreSkippedByDeferredAndOverlayWalks() {
        final FrameLayout activityRoot = new FrameLayout(context);
        activityRoot.layout(0, 0, 200, 200);

        final FakeTextureView activityTv = add(activityRoot, new FakeTextureView(context, Color.GREEN), 0, 0, 200, 200);

        // Simulate a React Native Modal host returning a child whose getRootView()
        // belongs to a separate Dialog window.
        final FrameLayout dialogRoot = new FrameLayout(context);
        dialogRoot.layout(0, 0, 200, 200);

        final FakeTextureView dialogTv = new FakeTextureView(context, Color.YELLOW) {
            @Override
            public View getRootView() {
                return dialogRoot;
            }
        };
        final View dialogOverlay = new View(context) {
            @Override
            public View getRootView() {
                return dialogRoot;
            }
        };
        add(activityRoot, dialogTv, 0, 0, 100, 100);
        add(activityRoot, dialogOverlay, 0, 0, 100, 100);

        final List<View> deferred = ViewShot.collectVisibleDeferredViews(activityRoot, false);
        assertEquals(1, deferred.size());
        assertEquals(activityTv, deferred.get(0));

        final List<View> overlays = ViewShot.collectOverlaysAbove(activityRoot, activityTv);
        assertTrue("dialog views in another window must not be treated as overlays", overlays.isEmpty());
    }
}
