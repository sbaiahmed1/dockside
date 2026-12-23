# Leave a test behind

A flow is a list of Maestro steps in the project's `.maestro` folder. It plays from the editor, with `rn_flow_run`, and in
CI with `maestro test`.

1. `rn_flow_record` with action `start`.
2. Action `step` with Maestro YAML, one or a few steps at a time. Each is played on the device and kept only if it passes, so
   go on from the screen it answers with. Begin with `- launchApp`, or the test depends on where the app happened to
   be. What the app keeps, such as a login or a cart, is still there after it.
3. Name elements by test ID (`#id` in the screen), else by all of their text. Points and pictures break on another device.
   Where an element has no name of its own, add a `testID` to the component.
4. After what matters, check it: `- assertVisible: "Order sent"`. Wait for what loads with `extendedWaitUntil`.
   A flow that checks nothing passes whatever the app shows.
5. Action `save` with a name, then `rn_flow_run` once from the start: a step can lean on something left from before, or on
   something you did with another tool in between.

- Check what is sent, too: `- assertRequest: {url: "/orders", method: POST, status: 201}` or, such as for analytics without
  consent, `- assertNoRequest: {url: "analytics"}`. They count from the last step that did something. Only Dockside checks
  them; CI skips them, so check the screen as well.
- Type a secret as `- inputText: "${APP_PASSWORD}"`. The flow keeps the name, and CI passes the value with `-e`.
- A flow that taps "Pay" pays, each time it plays. Ask the user before you record or play one that writes to a real server.
- A flow failed? Its last line says why. Look at the app before you change the flow: the test may be right.
