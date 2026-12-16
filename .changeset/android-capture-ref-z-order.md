---
"react-native-view-shot": patch
---

Android: `captureRef` (and the `view.draw()` fallback path of `captureScreen`) now preserves z-order when capturing `TextureView`s (and `SurfaceView`s with `handleGLSurfaceViewOnAndroid`) by compositing them in drawing order and re-drawing sibling overlays above each view clipped to its bounds. This keeps overlays visible on top of maps, video, or camera previews even for occluded, `opacity: 0`, or off-screen views.
