---
"react-native-view-shot": patch
---

`captureScreen` now includes alerts and modals. On Android, an `Alert.alert` and a `Modal` open their own window, which was missing from the capture, together with the dim behind it. On iOS, an open alert is the key window, so the capture showed only the alert and not the app behind it. Android draws each window the activity opened (its dialogs and their popups) on top of the capture. iOS draws every visible window of the scene, lowest first. Each window's `MaskView`s are filled right after that window, so a window above covers them. A window with `FLAG_SECURE` is drawn black, as in a system screenshot.
