package fr.greweb.reactnativeviewshot;

import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.view.View;

import com.facebook.react.bridge.UIManager;
import com.facebook.react.bridge.UIManagerListener;

import org.junit.Test;
import org.mockito.ArgumentCaptor;

public class RunAfterNextMountTest {

    @Test
    public void capturesOnceAfterTheNextDispatchThenUnregisters() {
        final UIManager uiManager = mock(UIManager.class);
        final ViewShot viewShot = mock(ViewShot.class);
        final View view = mock(View.class);
        when(uiManager.resolveView(7)).thenReturn(view);

        RNViewShotModule.runAfterNextMount(uiManager, viewShot);

        final ArgumentCaptor<UIManagerListener> listener = ArgumentCaptor.forClass(UIManagerListener.class);
        verify(uiManager).addUIManagerEventListener(listener.capture());

        listener.getValue().didMountItems(uiManager);
        listener.getValue().willMountItems(uiManager);
        verify(viewShot, never()).execute(any());

        listener.getValue().didDispatchMountItems(uiManager);
        listener.getValue().didDispatchMountItems(uiManager);

        final ArgumentCaptor<ViewShot.ViewResolver> resolver = ArgumentCaptor.forClass(ViewShot.ViewResolver.class);
        verify(viewShot, times(1)).execute(resolver.capture());
        verify(uiManager).removeUIManagerEventListener(listener.getValue());
        assertSame(view, resolver.getValue().resolveView(7));
    }
}
