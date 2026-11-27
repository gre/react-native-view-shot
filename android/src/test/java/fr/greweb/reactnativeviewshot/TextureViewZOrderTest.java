package fr.greweb.reactnativeviewshot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Point;
import android.os.Handler;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;

import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.uimanager.ReactOverflowView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java + Mockito tests for z-ordered {@link TextureView} compositing in
 * the software {@code view.draw()} path of {@link ViewShot}.
 *
 * <p>Verifies that off-screen / {@code opacity: 0} {@code captureRef} targets
 * containing {@code TextureView}s preserve overlay z-order (including React
 * Native {@code zIndex} and Android {@code elevation}/{@code getZ()}) without
 * relying on {@code PixelCopy}.
 */
public class TextureViewZOrderTest {

    private MockedStatic<Bitmap> bitmapStatics;
    private MockedConstruction<Point> points;
    private MockedConstruction<Canvas> canvases;
    private MockedConstruction<Matrix> matrices;
    private MockedConstruction<Paint> paints;

    private static Bitmap bitmapOf(int w, int h) {
        final Bitmap b = mock(Bitmap.class);
        when(b.getWidth()).thenReturn(w);
        when(b.getHeight()).thenReturn(h);
        when(b.getByteCount()).thenReturn(w * h * 4);
        when(b.compress(any(), anyInt(), any())).thenReturn(true);
        return b;
    }

    @Before
    public void setUp() {
        ViewShot.clearBitmapPool();
        points = mockConstruction(Point.class, (p, ctx) -> {
            if (ctx.arguments().size() == 2) {
                p.x = (Integer) ctx.arguments().get(0);
                p.y = (Integer) ctx.arguments().get(1);
            }
        });
        canvases = mockConstruction(Canvas.class);
        matrices = mockConstruction(Matrix.class);
        paints = mockConstruction(Paint.class);
        bitmapStatics = mockStatic(Bitmap.class);
        bitmapStatics.when(() -> Bitmap.createBitmap(anyInt(), anyInt(), any(Bitmap.Config.class)))
                .thenAnswer(inv -> bitmapOf(inv.getArgument(0), inv.getArgument(1)));
        bitmapStatics.when(() -> Bitmap.createScaledBitmap(any(Bitmap.class), anyInt(), anyInt(), anyBoolean()))
                .thenAnswer(inv -> bitmapOf(inv.getArgument(1), inv.getArgument(2)));
    }

    @After
    public void tearDown() {
        bitmapStatics.close();
        paints.close();
        matrices.close();
        canvases.close();
        points.close();
    }

    // ---- view hierarchy helpers ------------------------------------------

    private static <T extends View> T initView(T v, int w, int h) {
        when(v.getWidth()).thenReturn(w);
        when(v.getHeight()).thenReturn(h);
        when(v.getVisibility()).thenReturn(View.VISIBLE);
        when(v.getAlpha()).thenReturn(1f);
        when(v.getScaleX()).thenReturn(1f);
        when(v.getScaleY()).thenReturn(1f);
        when(v.getZ()).thenReturn(0f);
        return v;
    }

    private static View mockLeaf(int w, int h) {
        return initView(mock(View.class), w, h);
    }

    private static TextureView mockTextureView(int w, int h) {
        final TextureView tv = initView(mock(TextureView.class), w, h);
        when(tv.isOpaque()).thenReturn(true);
        return tv;
    }

    private static ViewGroup mockGroup(int w, int h, View... children) {
        final ViewGroup group = initView(mock(ViewGroup.class), w, h);
        attachChildren(group, children);
        return group;
    }

    private static void attachChildren(ViewGroup parent, View... children) {
        when(parent.getChildCount()).thenReturn(children.length);
        for (int i = 0; i < children.length; i++) {
            when(parent.getChildAt(i)).thenReturn(children[i]);
            when(children[i].getParent()).thenReturn(parent);
        }
    }

    private static void runCaptureRef(View root) {
        final Promise promise = mock(Promise.class);
        final ViewShot shot = new ViewShot(
                7, "png", ViewShot.Formats.PNG, 1.0, null, null, null,
                ViewShot.Results.BASE_64, false,
                mock(ReactApplicationContext.class), null, false, promise, Runnable::run);
        shot.execute(tag -> root);
        verify(promise, never()).reject(anyString(), anyString());
        verify(promise, never()).reject(anyString(), anyString(), any(Throwable.class));
        verify(promise).resolve(any());
    }

    // ---- getChildrenInDrawingOrder ---------------------------------------

    @Test
    public void getChildrenInDrawingOrderSortsByZStably() {
        final View a = mockLeaf(10, 10);
        final View b = mockLeaf(10, 10);
        final View c = mockLeaf(10, 10);
        when(a.getZ()).thenReturn(4f);
        when(b.getZ()).thenReturn(0f);
        when(c.getZ()).thenReturn(0f);

        final ViewGroup group = mockGroup(100, 100, a, b, c);
        assertEquals(Arrays.asList(b, c, a), ViewShot.getChildrenInDrawingOrder(group));
    }

    @Test
    public void getChildrenInDrawingOrderPreservesChildOrderWhenZEqual() {
        final View a = mockLeaf(10, 10);
        final View b = mockLeaf(10, 10);
        final View c = mockLeaf(10, 10);

        final ViewGroup group = mockGroup(100, 100, a, b, c);
        assertEquals(Arrays.asList(a, b, c), ViewShot.getChildrenInDrawingOrder(group));
    }

    // ---- collectVisibleDeferredViews -------------------------------------

    @Test
    public void collectsTextureViewInsideOpacityZeroRootShareCard() {
        final TextureView tv = mockTextureView(301, 201);
        final View overlay = mockLeaf(100, 40);
        final ViewGroup root = mockGroup(301, 301, tv, overlay);
        // Share card hidden via opacity: 0 on the captured root itself.
        when(root.getAlpha()).thenReturn(0f);

        final List<View> found = ViewShot.collectVisibleDeferredViews(root, false);
        assertEquals(1, found.size());
        assertSame(tv, found.get(0));
    }

    @Test
    public void skipsHiddenZeroSizeAndZeroAlphaDescendantTextureViews() {
        final TextureView visible = mockTextureView(100, 100);
        final TextureView gone = mockTextureView(100, 100);
        when(gone.getVisibility()).thenReturn(View.GONE);
        final TextureView zeroSize = mockTextureView(0, 100);
        final TextureView insideGoneParent = mockTextureView(100, 100);
        final ViewGroup goneParent = mockGroup(100, 100, insideGoneParent);
        when(goneParent.getVisibility()).thenReturn(View.GONE);
        final TextureView insideZeroAlphaParent = mockTextureView(100, 100);
        final ViewGroup zeroAlphaParent = mockGroup(100, 100, insideZeroAlphaParent);
        when(zeroAlphaParent.getAlpha()).thenReturn(0f);

        final ViewGroup root = mockGroup(400, 400,
                visible, gone, zeroSize, goneParent, zeroAlphaParent);

        final List<View> found = ViewShot.collectVisibleDeferredViews(root, false);
        assertEquals(1, found.size());
        assertSame(visible, found.get(0));
    }

    // ---- collectOverlaysAbove --------------------------------------------

    @Test
    public void collectOverlaysAboveFollowsDepthFirstDrawingOrderAcrossLevels() {
        final View bg = mockLeaf(400, 400);
        final View mapBack = mockLeaf(400, 300);
        final TextureView mapTv = mockTextureView(400, 300);
        final View mapMarker = mockLeaf(40, 40);
        final View mapCompass = mockLeaf(40, 40);
        when(mapCompass.getZ()).thenReturn(2f);
        // mapCompass is at child index 0, but its higher Z places it after mapMarker.
        final ViewGroup mapContainer = mockGroup(400, 300, mapCompass, mapBack, mapTv, mapMarker);

        final View footer = mockLeaf(400, 100);
        final View fab = mockLeaf(56, 56);
        when(fab.getZ()).thenReturn(6f);
        final View goneOverlay = mockLeaf(50, 50);
        when(goneOverlay.getVisibility()).thenReturn(View.GONE);
        final ViewGroup root = mockGroup(400, 400, fab, bg, mapContainer, footer, goneOverlay);

        final List<View> overlays = ViewShot.collectOverlaysAbove(root, mapTv);
        assertEquals(Arrays.asList(mapMarker, mapCompass, footer, fab), overlays);
    }

    @Test
    public void collectOverlaysAboveReturnsEmptyWhenTargetIsRoot() {
        final TextureView tv = mockTextureView(200, 200);
        assertTrue(ViewShot.collectOverlaysAbove(tv, tv).isEmpty());
    }

    // ---- end-to-end ViewShot draw ordering -------------------------------

    @Test
    public void captureRefRedrawsOverlaysAfterTextureViewOnOpacityZeroShareCard() {
        final View behind = mockLeaf(311, 211);
        final TextureView tv = mockTextureView(311, 211);
        final View badge = mockLeaf(80, 30);
        when(badge.getLeft()).thenReturn(16);
        when(badge.getTop()).thenReturn(24);
        final ViewGroup root = mockGroup(311, 411, behind, tv, badge);
        when(root.getAlpha()).thenReturn(0f);

        runCaptureRef(root);

        assertEquals(1, canvases.constructed().size());
        final Canvas canvas = canvases.constructed().get(0);
        final InOrder order = inOrder(root, tv, canvas, badge);
        order.verify(root).draw(canvas);
        order.verify(tv).getBitmap(any(Bitmap.class));
        order.verify(canvas).drawBitmap(any(Bitmap.class), eq(0f), eq(0f), any(Paint.class));
        order.verify(canvas).setMatrix(any(Matrix.class));
        order.verify(canvas).translate(16f, 24f);
        order.verify(badge).draw(canvas);

        // Views behind the TextureView must not be re-drawn on top of it.
        verify(behind, never()).draw(any(Canvas.class));
    }

    @Test
    public void multipleTextureViewsInterleaveOverlaysInZOrder() {
        final TextureView tvBottom = mockTextureView(313, 313);
        final View middleOverlay = mockLeaf(100, 40);
        final TextureView tvTop = mockTextureView(150, 150);
        final View topOverlay = mockLeaf(80, 30);
        final ViewGroup root = mockGroup(313, 313, tvBottom, middleOverlay, tvTop, topOverlay);

        runCaptureRef(root);

        final Canvas canvas = canvases.constructed().get(0);
        final InOrder order = inOrder(root, tvBottom, middleOverlay, tvTop, topOverlay);
        order.verify(root).draw(canvas);
        order.verify(tvBottom).getBitmap(any(Bitmap.class));
        order.verify(middleOverlay).draw(canvas);
        order.verify(topOverlay).draw(canvas);
        order.verify(tvTop).getBitmap(any(Bitmap.class));
        order.verify(topOverlay).draw(canvas);

        // middleOverlay sits below tvTop so it is only re-drawn once (after tvBottom).
        verify(middleOverlay, times(1)).draw(canvas);
        // topOverlay sits above both TextureViews so it is re-drawn after each.
        verify(topOverlay, times(2)).draw(canvas);
    }

    @Test
    public void translucentOverlayUsesSaveLayerAlphaWithoutDoubleApplyingParentPadding() {
        final TextureView tv = mockTextureView(317, 317);
        final View innerBadge = mockLeaf(60, 20);
        when(innerBadge.getLeft()).thenReturn(12);
        when(innerBadge.getTop()).thenReturn(14);
        when(innerBadge.getAlpha()).thenReturn(0.5f);

        final ViewGroup paddedWrapper = mockGroup(200, 100, innerBadge);
        when(paddedWrapper.getLeft()).thenReturn(10);
        when(paddedWrapper.getTop()).thenReturn(20);
        when(paddedWrapper.getPaddingLeft()).thenReturn(12);
        when(paddedWrapper.getPaddingTop()).thenReturn(14);
        when(paddedWrapper.getAlpha()).thenReturn(0.5f);

        // Put tv inside paddedWrapper before innerBadge so innerBadge is an overlay
        // whose ancestor (paddedWrapper) has non-zero padding.
        attachChildren(paddedWrapper, tv, innerBadge);
        final ViewGroup root = mockGroup(317, 317, paddedWrapper);

        runCaptureRef(root);

        final Canvas canvas = canvases.constructed().get(0);
        final InOrder order = inOrder(canvas, innerBadge);
        // For innerBadge: paddedWrapper translates by (10, 20) ONLY (no extra paddingLeft/Top),
        // then innerBadge translates by its own (12, 14).
        order.verify(canvas).setMatrix(any(Matrix.class));
        order.verify(canvas).translate(10f, 20f);
        order.verify(canvas).translate(12f, 14f);
        // Combined alpha = 0.5 * 0.5 = 0.25 -> round(0.25 * 255) = 64.
        order.verify(canvas).saveLayerAlpha(isNull(), eq(64));
        order.verify(innerBadge).draw(canvas);
    }

    @Test
    public void mixedSurfaceViewAndTextureViewCompositeInSingleZOrderPass() {
        final SurfaceView svBottom = initView(mock(SurfaceView.class), 319, 319);
        final View middleOverlay = mockLeaf(100, 40);
        final TextureView tvTop = mockTextureView(150, 150);
        final View topOverlay = mockLeaf(80, 30);
        final ViewGroup root = mockGroup(319, 319, svBottom, middleOverlay, tvTop, topOverlay);

        try (MockedStatic<PixelCopy> pixelCopy = mockStatic(PixelCopy.class);
             MockedConstruction<Handler> ignoredHandlers = mockConstruction(Handler.class)) {
            pixelCopy.when(() -> PixelCopy.request(
                    any(SurfaceView.class), any(Bitmap.class),
                    any(PixelCopy.OnPixelCopyFinishedListener.class), any(Handler.class)))
                    .thenAnswer(inv -> {
                        inv.getArgument(2, PixelCopy.OnPixelCopyFinishedListener.class)
                                .onPixelCopyFinished(PixelCopy.SUCCESS);
                        return null;
                    });

            final Promise promise = mock(Promise.class);
            final ViewShot shot = new ViewShot(
                    7, "png", ViewShot.Formats.PNG, 1.0, null, null, null,
                    ViewShot.Results.BASE_64, false,
                    mock(ReactApplicationContext.class), null, true, promise, Runnable::run);
            shot.execute(tag -> root);
            verify(promise).resolve(any());
        }

        final Canvas canvas = canvases.constructed().get(0);
        final InOrder order = inOrder(root, canvas, middleOverlay, tvTop, topOverlay);
        order.verify(root).draw(canvas);
        // SurfaceView bitmap drawn first, followed by middleOverlay & topOverlay
        order.verify(canvas).drawBitmap(any(Bitmap.class), eq(0f), eq(0f), any(Paint.class));
        order.verify(middleOverlay).draw(canvas);
        order.verify(topOverlay).draw(canvas);
        // Then TextureView above middleOverlay, followed only by topOverlay
        order.verify(tvTop).getBitmap(any(Bitmap.class));
        order.verify(topOverlay).draw(canvas);

        verify(middleOverlay, times(1)).draw(canvas);
        verify(topOverlay, times(2)).draw(canvas);
    }

    @Test
    public void reactOverflowHiddenAncestorClipsTextureViewAndOverlays() {
        final TextureView tv = mockTextureView(400, 400);
        final View badge = mockLeaf(80, 30);
        // Simulate ReactViewGroup: getClipChildren() == false, but ReactOverflowView
        // reports overflow = "hidden" at 200x150.
        final ViewGroup clippedContainer = initView(
                mock(ViewGroup.class, withSettings().extraInterfaces(ReactOverflowView.class)),
                200, 150);
        when(clippedContainer.getClipChildren()).thenReturn(false);
        when(((ReactOverflowView) clippedContainer).getOverflow()).thenReturn("hidden");
        attachChildren(clippedContainer, tv, badge);

        final ViewGroup root = mockGroup(321, 321, clippedContainer);
        runCaptureRef(root);

        final Canvas canvas = canvases.constructed().get(0);
        // Clipped once when drawing tv and once when drawing badge inside clippedContainer.
        verify(canvas, times(2)).clipRect(0, 0, 200, 150);
    }

    @Test
    public void skipsTextureViewInsideMaskedSubtree() {
        final TextureView maskedTv = mockTextureView(200, 200);
        final ViewGroup maskContainer = mockGroup(200, 200, maskedTv);
        final TextureView unmaskedTv = mockTextureView(200, 200);
        final ViewGroup root = mockGroup(400, 400, maskContainer, unmaskedTv);

        final List<View> found = ViewShot.collectVisibleDeferredViews(
                root, false, Collections.singleton(maskContainer));
        assertEquals(1, found.size());
        assertSame(unmaskedTv, found.get(0));
    }
}
