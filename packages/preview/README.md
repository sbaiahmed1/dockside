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

## Commands and panels

Your app can give Dockside its own debugging tools. They appear in the **App** tab, and AI agents get them
through Dockside's MCP tools (`rn_app_tools`, `rn_app_command`, `rn_app_panel`).

A **command** is a function Dockside runs in the app. Its arguments become a form:

```ts
import { command, panel } from "dockside-preview";

command(
  "Log in as a test user",
  async ({ email }) => {
    await auth.signIn(String(email), "test-password");
    return { user: auth.currentUser?.id };
  },
  {
    description: "Signs in without typing, to reach the screens behind the login.",
    args: { email: { type: "string", default: "test@example.com" } },
  },
);

command("Empty the cart", () => store.dispatch(cartCleared()));
```

An argument is `"string"`, `"number"` or `"boolean"`, or an object with `type` and optionally `default`,
`description` and `choices` (a list to choose from). What the handler returns, or resolves to, is shown as
the command's result; an error it throws is shown as the failure.

A **panel** is data Dockside shows as a tree and reads again when you ask:

```ts
panel("Cart", () => store.getState().cart, { description: "What is in the cart now." });
panel("Feature flags", () => flags.all());
```

Register them in a module the app imports (for example next to the store). Both return a function that
removes them, for a `useEffect` clean-up, and both do nothing in release builds.

