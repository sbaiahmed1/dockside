# dockside-preview

Shows React Native components on their own, on the simulator or emulator, from
Dockside, the React Native and Expo plugin for WebStorm.

```sh
npm install --save-dev dockside-preview
```

```tsx
import { preview } from "dockside-preview";

export function PrimaryButton({ title }: { title: string }) {
  /* … */
}

preview(<PrimaryButton title="Save" />);
```

WebStorm shows a ▶ icon next to each `preview(…)` call. Click it to show that component alone on the device, and
edit its props from the IDE: those the preview sets, and those its props type declares (with their defaults).
Release builds ignore `preview()` calls.

## Providers (Redux, navigation, theme)

A preview is shown as a root of its own, outside your app's providers. Put the ones the component needs around
it; the props form still edits the component, not the providers:

```tsx
preview(
  <Provider store={store}>
    <NavigationContainer>
      <Header showSignIn />
    </NavigationContainer>
  </Provider>,
);
```

Or with the `wrapper` option:

```tsx
const Providers = ({ children }) => <Provider store={store}>{children}</Provider>;
preview(<Header showSignIn />, { wrapper: Providers });
```

## Size and layout

By default a preview gets the whole screen, as a screen's content does: the component at the top, full width,
and a root with `flex: 1` fills the screen. Give a component the size it has in the app, or centre a small one:

```tsx
preview(<ActionCard title="Scan" />, { height: 160 });              // a card in a row of fixed height
preview(<ActionCard title="Scan" />, { width: 180, height: 240 });  // a card in a grid
preview(<PrimaryButton title="Save" />, { layout: "centered" });    // its own height, centred
```
