# @dockside/preview

Shows React Native components on their own, on the simulator or emulator, from
Dockside, the React Native and Expo plugin for WebStorm.

```sh
npm install --save-dev @dockside/preview
```

```tsx
import { preview } from "@dockside/preview";

export function PrimaryButton({ title }: { title: string }) {
  /* … */
}

preview(<PrimaryButton title="Save" />);
```

WebStorm shows a ▶ icon next to each `preview(…)` call. Click it to show that component alone on the device, and
edit its props from the IDE. Release builds ignore `preview()` calls.
