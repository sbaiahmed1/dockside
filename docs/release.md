# Releasing to JetBrains Marketplace

Everything below runs from the repository root. Secrets come from the environment only.

## 1. Check

    ./gradlew :plugin:test :plugin:verifyPlugin :plugin:buildPlugin

`verifyPlugin` checks against the installed WebStorm (`localIdePath` in `~/.gradle/gradle.properties`); remove that
line to check against JetBrains' recommended set of IDEs, which are downloaded. It currently reports
"Compatible", with no internal API. The remaining deprecated and experimental usages are warnings.

## 2. Sign and notarize the iOS helper (needs an Apple Developer ID)

The helper is always signed with the hardened runtime. Without an identity, it is signed ad hoc, which
only works on the machine that built it.

1. Create a **Developer ID Application** certificate (developer.apple.com → Certificates) and install it
   in the login keychain. `security find-identity -p codesigning -v` lists it.
2. Store notary credentials once:
   `xcrun notarytool store-credentials dockside-notary --apple-id <id> --team-id <TEAMID>`.
3. Build:

       export DOCKSIDE_SIGN_IDENTITY="Developer ID Application: <Name> (<TEAMID>)"
       export DOCKSIDE_NOTARY_PROFILE=dockside-notary
       ./gradlew :plugin:notarizeSimHelper :plugin:buildPlugin

   A bare executable cannot be stapled; Gatekeeper finds the ticket online.

## 3. Sign the plugin and publish

1. Make a key and a certificate chain (see "Plugin Signing" in the IntelliJ Platform docs), then export
   `CERTIFICATE_CHAIN`, `PRIVATE_KEY` and `PRIVATE_KEY_PASSWORD`.
2. Make a Marketplace token (plugins.jetbrains.com → My Tokens) and export `PUBLISH_TOKEN`.
3. Set `pluginVersion` in gradle.properties: `0.2.0-beta.1` goes to the beta channel, `0.2.0` to the
   default one. Update `<change-notes>` in plugin.xml.
4. Upload: `./gradlew :plugin:signPlugin :plugin:publishPlugin`. The first upload has to be done by hand on
   plugins.jetbrains.com (it creates the plugin page); later ones can use `publishPlugin`.

## 4. Before the first release

- **Name.** "Dockside" (id `dev.dockside.reactnative`) is a working name. Check that it is free on the
  Marketplace and not someone's trademark. The name is set in `plugin.xml` (`<name>`, `<vendor>`, and the
  id, which cannot change after the first upload) and in the tool window title.
- **Vendor.** `<vendor>` needs your name or company, with an email or URL.
- **Licence / EULA.** Choose the plugin's licence; the Marketplace asks for it on upload.
- **Notices.** THIRD_PARTY_NOTICES.md; the helper's licence text ships as `bin/sim-helper-NOTICES.txt`.
