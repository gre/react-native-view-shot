---
"react-native-view-shot": patch
---

Android (new architecture): capture through a `UIManagerListener` instead of the deprecated Fabric `addUIBlock` interop. iOS: fix the `-Wundeclared-selector` warning on `nativeId`.
