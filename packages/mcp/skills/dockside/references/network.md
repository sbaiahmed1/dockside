# Requests that fail or never end

1. `rn_network_requests`, then `rn_network_request_details` with its id: status, headers, both bodies and the code that sent it.
   GraphQL errors can come with status 200: they are listed with the request.
2. Not in the list: it shows only the newest 50, so raise `limit`, or repeat the action and wait with `rn_await_request`, which
   lists what the app sent instead. If it really is not sent, look for the condition before it in the code.
3. Is it the server or the app? `rn_network_resend` sends it again, changed if you like, with the app's
   cookies. The server treats it as a new request: ask the user before you repeat one that writes, such as a payment,
   an order or a message.
4. Try the other cases with `rn_network_mocks`: an error status, an empty list, a slow answer (`delayMs`), a request paused
   until `rn_network_release`. `rn_network_conditions` takes the app offline or slows it down.
   Both act on `fetch` and `XMLHttpRequest` only: requests that native code makes, such as images, go on as before.
   `rules` replaces every rule there is, and the list does not show their bodies, so you cannot put them back. Call
   `rn_network_mocks` without `rules` first: if it lists any, they are the user's, so ask before you replace them.
5. When you are done, end each paused request with `rn_network_release` and `proceed` false: removing its rule does not end
   it. The default sends it on to the server, so ask the user first when it writes. Then remove your rules (`rules` as
   `[]`) and restore the network, or the next run is misleading.

To check that nothing is sent, such as analytics without consent, use `rn_await_request` for its absence.
