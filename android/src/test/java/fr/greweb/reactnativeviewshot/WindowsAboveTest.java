package fr.greweb.reactnativeviewshot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewGroupOverlay;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * captureScreen draws the windows above the activity (alerts, dialogs, a
 * Modal) on top of the activity's pixels (#794). These tests pin which
 * windows are picked, and that the software draw used below Android 14
 * puts every parent of a TextureView back as it was.
 */
public class WindowsAboveTest {

    private MockedStatic<Bitmap> bitmapStatics;
    private MockedConstruction<BitmapDrawable> drawables;

    @Before
    public void setUp() {
        bitmapStatics = mockStatic(Bitmap.class);
        bitmapStatics.when(() -> Bitmap.createBitmap(anyInt(), anyInt(), any(Bitmap.Config.class)))
            .thenAnswer(inv -> mock(Bitmap.class));
        // The JVM stub of BitmapDrawable forgets its bitmap, and the cleanup recycles it.
        drawables = mockConstruction(BitmapDrawable.class, (d, ctx) ->
            when(d.getBitmap()).thenReturn((Bitmap) ctx.arguments().get(1)));
    }

    @After
    public void tearDown() {
        drawables.close();
        bitmapStatics.close();
    }

    // ---- selectWindowsAbove ----------------------------------------------

    private static View window(boolean attached, int visibility, int width, int height) {
        final View v = mock(View.class);
        when(v.isAttachedToWindow()).thenReturn(attached);
        when(v.getWindowVisibility()).thenReturn(visibility);
        when(v.getWidth()).thenReturn(width);
        when(v.getHeight()).thenReturn(height);
        return v;
    }

    @Test
    public void picksTheVisibleWindowsAboveTheActivityLowestFirst() {
        final View below = window(true, View.VISIBLE, 100, 100);
        final View decor = window(true, View.VISIBLE, 100, 100);
        final View dialog = window(true, View.VISIBLE, 80, 40);
        final View hidden = window(true, View.GONE, 80, 40);
        final View detached = window(false, View.VISIBLE, 80, 40);
        final View empty = window(true, View.VISIBLE, 0, 40);
        final View alert = window(true, View.VISIBLE, 60, 30);

        final List<View> result = ViewShot.selectWindowsAbove(
            Arrays.asList(below, decor, dialog, hidden, detached, empty, "not a view", alert), decor);

        assertEquals(Arrays.asList(dialog, alert), result);
    }

    @Test
    public void picksNoWindowWhenTheActivityIsNotListed() {
        final View decor = window(true, View.VISIBLE, 100, 100);
        final View dialog = window(true, View.VISIBLE, 80, 40);

        assertTrue(ViewShot.selectWindowsAbove(Arrays.asList(dialog), decor).isEmpty());
    }

    // ---- drawInSoftware --------------------------------------------------

    /** A parent that remembers setWillNotDraw, so the test can read its last value. */
    private static ViewGroup parent(boolean willNotDraw, View... children) {
        final ViewGroup g = mock(ViewGroup.class);
        final AtomicBoolean state = new AtomicBoolean(willNotDraw);
        when(g.willNotDraw()).thenAnswer(inv -> state.get());
        doAnswer(inv -> {
            state.set(inv.getArgument(0));
            return null;
        }).when(g).setWillNotDraw(anyBoolean());
        when(g.getOverlay()).thenReturn(mock(ViewGroupOverlay.class));
        when(g.getChildCount()).thenReturn(children.length);
        for (int i = 0; i < children.length; i++) {
            when(g.getChildAt(i)).thenReturn(children[i]);
        }
        when(g.getWidth()).thenReturn(100);
        when(g.getHeight()).thenReturn(100);
        return g;
    }

    private static TextureView texture(Bitmap pixels) {
        final TextureView t = mock(TextureView.class);
        when(t.isAvailable()).thenReturn(true);
        when(t.getBitmap()).thenReturn(pixels);
        return t;
    }

    @Test
    public void aTextureWithNoBitmapDoesNotShiftTheCleanupToTheWrongParent() {
        final TextureView empty = texture(null);
        final Bitmap pixels = mock(Bitmap.class);
        final TextureView drawn = texture(pixels);
        final ViewGroup emptyParent = parent(true, empty);
        final ViewGroup drawnParent = parent(true, drawn);
        when(empty.getParent()).thenReturn(emptyParent);
        when(drawn.getParent()).thenReturn(drawnParent);
        final ViewGroup root = parent(false, emptyParent, drawnParent);

        ViewShot.drawInSoftware(root);

        final BitmapDrawable patch = drawables.constructed().get(0);
        verify(drawnParent.getOverlay()).add(patch);
        verify(drawnParent.getOverlay()).remove(patch);
        assertTrue("the parent's willNotDraw is restored", drawnParent.willNotDraw());
        verify(emptyParent, never()).setWillNotDraw(anyBoolean());
        verify(emptyParent.getOverlay(), never()).remove(any(BitmapDrawable.class));
        verify(pixels).recycle();
    }

    @Test
    public void aParentWithTwoTexturesGetsItsOwnValueBack() {
        final TextureView first = texture(mock(Bitmap.class));
        final TextureView second = texture(mock(Bitmap.class));
        final ViewGroup shared = parent(true, first, second);
        when(first.getParent()).thenReturn(shared);
        when(second.getParent()).thenReturn(shared);
        final ViewGroup root = parent(false, shared);

        ViewShot.drawInSoftware(root);

        assertTrue("the first saved value wins", shared.willNotDraw());
        final InOrder order = inOrder(shared.getOverlay());
        order.verify(shared.getOverlay()).remove(drawables.constructed().get(1));
        order.verify(shared.getOverlay()).remove(drawables.constructed().get(0));
    }

    @Test
    public void theRootIsDrawnWithThePatchesInPlace() {
        final TextureView drawn = texture(mock(Bitmap.class));
        final ViewGroup drawnParent = parent(true, drawn);
        when(drawn.getParent()).thenReturn(drawnParent);
        final ViewGroup root = parent(false, drawnParent);

        ViewShot.drawInSoftware(root);

        final BitmapDrawable patch = drawables.constructed().get(0);
        final InOrder order = inOrder(drawnParent.getOverlay(), root);
        order.verify(drawnParent.getOverlay()).add(patch);
        order.verify(root).draw(any());
        order.verify(drawnParent.getOverlay()).remove(patch);
    }
}
