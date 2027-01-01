---
"react-native-view-shot": patch
---

List the `types` condition first in `exports`, so TypeScript projects with `react-native` in `customConditions` use the published declarations instead of type-checking the source.
