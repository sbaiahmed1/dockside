# Before a store release

These tools are not listed. `rn_more_tools` gives their arguments. Run them as steps of `rn_sequence`:

- `rn_release_checks` with kind `store`: privacy manifest, permission texts, icons, versions, signing.
- `rn_release_checks` with kind `security`: secrets in the bundle, tokens in plain storage, plain HTTP.
- `rn_app_size`: what the build is made of, and the change since the last report.
- `rn_translations`: missing keys, empty values, placeholders that differ.

Then `rn_accessibility_audit` with scope `all`, which opens the routes one by one. It cannot open those that need parameters,
or that are only reached from another screen: `screens` marks them `notAudited`. Go to each and audit it with scope `screen`,
or say that it was not checked.

Report errors first, each with its file and line. Where a finding has none, give the screen and the element. Ask before you change signing, permission texts or translations: their
wording and keys are the user's to decide.
